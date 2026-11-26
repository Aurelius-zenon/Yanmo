#!/usr/bin/env bash
# scripts/verify-compose.sh —— compose 运行态验收（在装了 Docker 的 Linux 上跑）
#
# 对应 checklist 第 102 条（REQ-F-18 / REQ-NF-08），一次跑完四件事：
#   1. `docker compose up -d --build` 后 60s 内 /healthz 的 app/db/ai 三项全绿；
#   2. AI 端口没有被发布到宿主机（只能经 app 访问）；
#   3. 登录 + 受保护接口 + 已迁移页面 200；
#   4. `docker compose stop ai` 后主站非 AI 页面 100% 可用、/healthz 的 ai 变红。
#
# 用法：
#   bash scripts/verify-compose.sh
#   KEEP=1 bash scripts/verify-compose.sh   # 失败时保留容器，便于人工排查
#
# 依赖：docker（含 compose v2）、curl。首次构建需要能拉取基础镜像。

set -uo pipefail

REPO="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO"

BASE="http://127.0.0.1:8080"
BUDGET="${BUDGET:-60}"
KEEP="${KEEP:-0}"
PASS=0
FAIL=0

say() { printf '%s\n' "$*"; }
ok()   { PASS=$((PASS+1)); say "[PASS] $*"; }
bad()  { FAIL=$((FAIL+1)); say "[FAIL] $*"; }

cleanup() {
    if [ "$FAIL" -gt 0 ] && [ "$KEEP" = "1" ]; then
        say "保留容器（KEEP=1）。排查命令：docker compose ps / docker compose logs"
        return
    fi
    docker compose down >/dev/null 2>&1 || true
}
trap cleanup EXIT

# ── 0) 前置：docker 可用、端口空闲、.env 就绪 ────────────────────────────────
if ! command -v docker >/dev/null 2>&1; then
    say "找不到 docker，无法执行运行态验收"; exit 2
fi
docker compose version >/dev/null 2>&1 || { say "docker compose v2 不可用"; exit 2; }

for port in 8080 8090; do
    if (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
        say "端口 $port 已被占用，请先停掉旧服务（本机 smoke 或旧容器）"; exit 2
    fi
done

if [ ! -f .env ]; then
    say "未找到 .env，按 .env.example 生成一份（随机口令，仅本机使用）"
    rand() { openssl rand -hex 16 2>/dev/null || head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n'; }
    {
        echo "APP_PASSWORD=compose-verify-password"
        echo "JWT_SECRET=$(rand)"
        echo "INTERNAL_TOKEN=$(rand)"
        echo "YANMO_SEED_SAMPLE=true"
    } > .env
fi

# ── 1) 起服务并等 healthz ────────────────────────────────────────────────────
say "构建并启动（首次需要拉镜像，可能较慢）…"
if ! docker compose up -d --build; then
    bad "compose up 失败"
    docker compose ps || true
    exit 1
fi

deadline=$(( $(date +%s) + BUDGET ))
ready=0
while [ "$(date +%s)" -lt "$deadline" ]; do
    body="$(curl -fsS --max-time 3 "$BASE/healthz" 2>/dev/null || true)"
    if printf '%s' "$body" | grep -q '"app":"ok"' \
       && printf '%s' "$body" | grep -q '"db":"ok"' \
       && printf '%s' "$body" | grep -q '"ai":"ok"'; then
        ready=1
        break
    fi
    sleep 2
done
if [ "$ready" = "1" ]; then
    ok "cold-start-${BUDGET}s  ${body}"
else
    bad "healthz 在 ${BUDGET}s 内未全绿：${body:-<空>}"
    docker compose ps || true
    docker compose logs --tail=40 || true
    exit 1
fi

# ── 2) AI 端口未发布到宿主机 ─────────────────────────────────────────────────
if curl -fsS --max-time 2 "http://127.0.0.1:8090/internal/v1/health" >/dev/null 2>&1; then
    bad "8090 在宿主机可达（AI 不应发布端口）"
else
    ok "ai-port-not-published  宿主机 curl 8090 失败（符合 expose-only）"
fi

# ── 3) 鉴权边界 + 登录 + 受保护接口 + 页面 ───────────────────────────────────
code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$BASE/api/documents")"
[ "$code" = "401" ] && ok "api-without-token-401" || bad "未带 token 期望 401，实际 $code"

password="$(grep -E '^APP_PASSWORD=' .env | head -1 | cut -d= -f2-)"
login="$(curl -sS --max-time 10 -H 'Content-Type: application/json' \
    -d "{\"password\":\"$password\"}" "$BASE/api/auth/login")"
token="$(printf '%s' "$login" | sed -n 's/.*"token":"\([^"]*\)".*/\1/p')"
[ -n "$token" ] && ok "login  JWT 已签发" || { bad "login 失败：$login"; exit 1; }

docs_code="$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $token" "$BASE/api/documents")"
[ "$docs_code" = "200" ] && ok "documents-api" || bad "documents 期望 200，实际 $docs_code"

due_code="$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $token" "$BASE/api/cards/due?limit=5")"
[ "$due_code" = "200" ] && ok "due-cards-api" || bad "cards/due 期望 200，实际 $due_code"

for p in / /review /import /reader/1; do
    c="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$BASE$p")"
    [ "$c" = "200" ] && ok "page$p" || bad "page$p 期望 200，实际 $c"
done

# ── 4) AI 缺席回归 ───────────────────────────────────────────────────────────
say "停掉 ai 容器…"
docker compose stop ai >/dev/null 2>&1 || true
sleep 3

page_ok=1
for p in / /review /import /reader/1; do
    c="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$BASE$p" 2>/dev/null || echo 000)"
    [ "$c" = "200" ] || page_ok=0
done
[ "$page_ok" = "1" ] && ok "ai-down-pages-available  停 AI 后页面仍 100% 200" \
                     || bad "停 AI 后存在非 200 页面"

h2="$(curl -fsS --max-time 5 "$BASE/healthz" 2>/dev/null || true)"
if printf '%s' "$h2" | grep -q '"app":"ok"' && ! printf '%s' "$h2" | grep -q '"ai":"ok"'; then
    ok "ai-down-healthz-alive  $h2"
else
    bad "停 AI 后 healthz 期望 app=ok 且 ai!=ok，实际：${h2:-<空>}"
fi

c="$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 -H "Authorization: Bearer $token" "$BASE/api/documents")"
[ "$c" = "200" ] && ok "ai-down-documents-api" || bad "停 AI 后 documents 期望 200，实际 $c"

# ── 汇总 ─────────────────────────────────────────────────────────────────────
say ""
say "===== $((PASS+FAIL)) 项检查，失败 $FAIL 项 ====="
[ "$FAIL" -eq 0 ] && exit 0 || exit 1
