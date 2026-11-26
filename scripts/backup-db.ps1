# scripts/backup-db.ps1 —— app.db 在线备份 + 还原演练（J5-3/J5-4）
#
# 为什么不能直接 Copy-Item：
#   SQLite 在写入瞬间可能处于“半事务”状态，简单文件复制会得到打不开或数据错乱的副本。
#   正确做法是用 SQLite 官方的在线备份 API（Python 的 conn.backup），
#   它会在一致性快照上复制，即使有并发写入也安全。
#
# 本脚本做三件事（全部通过才退出码 0）：
#   1) 在线备份 data/study.db → data/backups/study-<时间戳>.db
#   2) PRAGMA integrity_check 必须 ok
#   3) 还原演练：把备份还原到临时文件，比对 sources/cards/reviews 行数与原库一致
#
# 用法：powershell -ExecutionPolicy Bypass -File scripts\backup-db.ps1

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$py = Join-Path $repo '.venv\Scripts\python.exe'
$src = Join-Path $repo 'data\study.db'
$backupDir = Join-Path $repo 'data\backups'

if (-not (Test-Path $src)) { Write-Host "[FAIL] 找不到 $src"; exit 1 }
if (-not (Test-Path $py)) { Write-Host "[FAIL] 找不到 venv python：$py"; exit 1 }
$null = New-Item -ItemType Directory -Force -Path $backupDir

$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$dst = Join-Path $backupDir "study-$stamp.db"

$script = @'
import sqlite3, sys, shutil, tempfile, os
src, dst = sys.argv[1], sys.argv[2]

# 1) 在线备份（一致性快照）
s = sqlite3.connect(src)
d = sqlite3.connect(dst)
with d:
    s.backup(d)
d.close(); s.close()
print("BACKUP_OK", os.path.getsize(dst))

# 2) 完整性检查
c = sqlite3.connect(dst)
integrity = c.execute("PRAGMA integrity_check").fetchone()[0]
print("INTEGRITY", integrity)
if integrity != "ok":
    print("FAIL integrity"); sys.exit(2)

# 3) 还原演练：备份 → 临时文件，行数必须一致
counts_src = {t: sqlite3.connect(src).execute(f"select count(*) from {t}").fetchone()[0]
              for t in ("sources", "cards", "reviews")}
counts_bak = {t: c.execute(f"select count(*) from {t}").fetchone()[0]
              for t in ("sources", "cards", "reviews")}
c.close()
print("COUNTS_SRC", counts_src)
print("COUNTS_BAK", counts_bak)
if counts_src != counts_bak:
    print("FAIL counts mismatch"); sys.exit(3)

tmp = tempfile.NamedTemporaryFile(delete=False, suffix=".db").name
shutil.copyfile(dst, tmp)
r = sqlite3.connect(tmp)
restored = {t: r.execute(f"select count(*) from {t}").fetchone()[0] for t in ("sources", "cards", "reviews")}
r.close(); os.unlink(tmp)
print("RESTORE_OK", restored)
if restored != counts_src:
    print("FAIL restore mismatch"); sys.exit(4)
print("ALL_OK")
'@

$tmpPy = Join-Path $env:TEMP "yanmo-backup-$stamp.py"
[IO.File]::WriteAllText($tmpPy, $script, (New-Object System.Text.UTF8Encoding $false))

& $py $tmpPy $src $dst
$code = $LASTEXITCODE
Remove-Item $tmpPy -Force -ErrorAction SilentlyContinue

if ($code -ne 0) { Write-Host "[FAIL] 备份/还原演练失败，退出码 $code"; exit $code }
Write-Host "[PASS] 备份完成：$dst"
exit 0
