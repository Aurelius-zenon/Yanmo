# scripts/smoke.ps1 —— 冷启动冒烟 + AI 缺席回归（J5-3）
#
# 用途：一条命令验证「双服务能起来、核心链路通、AI 挂了主站还能用」。
# 这是发布前的最后一道闸门：任何一项 FAIL 都不该发版。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts\smoke.ps1
#   powershell -ExecutionPolicy Bypass -File scripts\smoke.ps1 -SkipAiAbsence   # 跳过停机回归
#
# 设计说明：
#   - 不用 curl.exe 拼参数，用 Invoke-WebRequest/RestMethod，避免 Windows 引号地狱；
#   - 每个断言独立 try/catch，收集结果后统一打印，一次跑完能看到全部问题；
#   - 结束后无论成败都清理自己启动的进程，不留孤儿占端口。

param(
    [switch]$SkipAiAbsence,
    [int]$StartupBudgetSeconds = 60
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$jar = Join-Path $repo 'yanmo-app\target\yanmo-app-1.0.0-SNAPSHOT.jar'
$python = Join-Path $repo '.venv\Scripts\python.exe'
$base = 'http://127.0.0.1:8080'
$internalToken = 'smoke-internal-token'
$password = 'smoke-password'

$results = New-Object System.Collections.ArrayList
$procs = @()

function Add-Result([string]$name, [bool]$ok, [string]$detail) {
    $null = $results.Add([pscustomobject]@{ Name = $name; Ok = $ok; Detail = $detail })
    $flag = if ($ok) { 'PASS' } else { 'FAIL' }
    Write-Host ("[{0}] {1}  {2}" -f $flag, $name, $detail)
}

function Test-PortFree([int]$port) {
    $hit = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue
    return ($null -eq $hit)
}

function Wait-Http([string]$url, [int]$seconds) {
    $deadline = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $deadline) {
        try {
            $r = Invoke-WebRequest -Uri $url -UseBasicParsing -TimeoutSec 3
            if ($r.StatusCode -eq 200) { return $true }
        } catch { Start-Sleep -Milliseconds 800 }
    }
    return $false
}

# ── 0) 前置：端口必须空闲、jar 必须存在 ─────────────────────────────────────
if (-not (Test-PortFree 8080)) { Add-Result 'port-8080-free' $false '8080 已被占用，先停掉旧进程'; exit 1 }
if (-not (Test-PortFree 8090)) { Add-Result 'port-8090-free' $false '8090 已被占用，先停掉旧进程'; exit 1 }
if (-not (Test-Path $jar)) { Add-Result 'jar-exists' $false "找不到 $jar，先执行 mvn -DskipTests package"; exit 1 }
Add-Result 'preconditions' $true 'ports free, jar present'

try {
    # ── 1) 冷启动双服务 ─────────────────────────────────────────────────────
    $env:INTERNAL_TOKEN = $internalToken
    $ai = Start-Process -FilePath $python -PassThru -WindowStyle Hidden `
        -ArgumentList '-m', 'uvicorn', 'agents.app:app', '--host', '127.0.0.1', '--port', '8090' `
        -WorkingDirectory $repo
    $procs += $ai

    $env:APP_PASSWORD = $password
    $env:INTERNAL_TOKEN = $internalToken
    $app = Start-Process -FilePath 'java' -PassThru -WindowStyle Hidden `
        -ArgumentList '-jar', $jar, "--yanmo.static-dir=$repo\ui\static" `
        -WorkingDirectory (Join-Path $repo 'yanmo-app')
    $procs += $app

    # ── 2) 60s 预算内 /healthz 全绿（app/db/ai 三项）───────────────────────
    $ready = Wait-Http "$base/healthz" $StartupBudgetSeconds
    if (-not $ready) {
        Add-Result 'cold-start-60s' $false "健康检查在 $StartupBudgetSeconds 秒内未就绪"
        throw 'cold start timeout'
    }
    $health = (Invoke-WebRequest -Uri "$base/healthz" -UseBasicParsing).Content | ConvertFrom-Json
    $allOk = ($health.app -eq 'ok') -and ($health.db -eq 'ok') -and ($health.ai -eq 'ok')
    Add-Result 'cold-start-60s' $allOk ("app={0} db={1} ai={2} llm={3}" -f $health.app, $health.db, $health.ai, $health.llm)

    # ── 3) 鉴权边界 ─────────────────────────────────────────────────────────
    try {
        Invoke-WebRequest -Uri "$base/api/documents" -UseBasicParsing -TimeoutSec 5 | Out-Null
        Add-Result 'api-without-token-401' $false '未带 token 竟然拿到了 200'
    } catch {
        $code = $_.Exception.Response.StatusCode.value__
        Add-Result 'api-without-token-401' ($code -eq 401) "status=$code"
    }

    # ── 4) 登录 → 核心接口 ──────────────────────────────────────────────────
    $loginBody = @{ password = $password } | ConvertTo-Json
    $login = Invoke-RestMethod -Uri "$base/api/auth/login" -Method Post -ContentType 'application/json' -Body $loginBody
    $headers = @{ Authorization = "Bearer $($login.data.token)" }
    Add-Result 'login' ([bool]$login.data.token) 'JWT 已签发'

    $docs = Invoke-RestMethod -Uri "$base/api/documents" -Headers $headers
    Add-Result 'documents-api' ($docs.ok -eq $true) ("count=" + $docs.data.Count)

    $due = Invoke-RestMethod -Uri "$base/api/cards/due?limit=50" -Headers $headers
    Add-Result 'due-cards-api' ($due.ok -eq $true) ("due=" + $due.data.Count)

    # ── 5) 页面：已迁移 200 / 未迁移 404（绞杀期语义）──────────────────────
    foreach ($p in @('/', '/review', '/import', '/reader/1', '/tracker')) {
        $code = 0
        try { $code = (Invoke-WebRequest -Uri "$base$p" -UseBasicParsing -TimeoutSec 5).StatusCode }
        catch { $code = $_.Exception.Response.StatusCode.value__ }
        Add-Result "page$p" ($code -eq 200) "status=$code"
    }
    foreach ($p in @('/search')) {
        $code = 0
        try { $code = (Invoke-WebRequest -Uri "$base$p" -UseBasicParsing -TimeoutSec 5).StatusCode }
        catch { $code = $_.Exception.Response.StatusCode.value__ }
        Add-Result "unmigrated$p-404" ($code -eq 404) "status=$code"
    }

    # ── 6) AI 缺席回归：停掉 AI，主站非 AI 页面必须 100% 可用 ───────────────
    if (-not $SkipAiAbsence) {
        Stop-Process -Id $ai.Id -Force -ErrorAction SilentlyContinue
        Start-Sleep -Seconds 3

        $pageOk = $true
        foreach ($p in @('/', '/review', '/import', '/reader/1')) {
            try {
                $c = (Invoke-WebRequest -Uri "$base$p" -UseBasicParsing -TimeoutSec 5).StatusCode
                if ($c -ne 200) { $pageOk = $false }
            } catch { $pageOk = $false }
        }
        Add-Result 'ai-down-pages-available' $pageOk '停 AI 后主站页面仍 200'

        $h2 = (Invoke-WebRequest -Uri "$base/healthz" -UseBasicParsing -TimeoutSec 5).Content | ConvertFrom-Json
        Add-Result 'ai-down-healthz-alive' ($h2.app -eq 'ok' -and $h2.ai -ne 'ok') ("app={0} ai={1}" -f $h2.app, $h2.ai)

        $docs2 = Invoke-RestMethod -Uri "$base/api/documents" -Headers $headers
        Add-Result 'ai-down-documents-api' ($docs2.ok -eq $true) '非 AI 接口不受影响'
    }
}
catch {
    Add-Result 'unexpected-error' $false $_.Exception.Message
}
finally {
    foreach ($p in $procs) {
        if ($p -and -not $p.HasExited) { Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue }
    }
}

# ── 汇总 ────────────────────────────────────────────────────────────────────
$failed = ($results | Where-Object { -not $_.Ok }).Count
Write-Host ''
Write-Host ("===== {0} 项检查，失败 {1} 项 =====" -f $results.Count, $failed)
if ($failed -gt 0) {
    $results | Where-Object { -not $_.Ok } | ForEach-Object { Write-Host ("  FAIL: {0} -> {1}" -f $_.Name, $_.Detail) }
    exit 1
}
exit 0
