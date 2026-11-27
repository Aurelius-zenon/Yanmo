/*
 * ingest-notify.js —— 后台研磨任务的“全站传令兵”
 *
 * 背景：
 *   上传资料后的建索引要等 AI 切块/嵌入，几十秒都有可能。导入接口现在只做
 *   “落盘 + 写 sources 行”就立刻返回，索引在服务端后台继续——所以用户切页、
 *   刷新、去读书都不影响。完成结果需要有人告诉用户，这个脚本就干这件事：
 *
 *   1. 轮询 GET /api/documents/import-jobs（有任务 3s，空闲 12s）；
 *   2. 任务结束（done / failed）且本机还没提示过 → 弹一条水墨提示，可直开展卷；
 *   3. 把任务列表以 yanmo:ingest-jobs 事件广播给当前页面（典藏页据此更新卡片）。
 *
 * 为什么放在 <head>：
 *   spa-nav 只替换 body.innerHTML，head 里的脚本跨页常驻，轮询不会因为换页断掉；
 *   toast 节点放在 body 里会被换页清掉，所以每次需要时再 ensure 一次。
 */
(function () {
    'use strict';

    if (window.YanMoIngest) return;

    var TOKEN_KEY = 'yanmo_token';
    var ACK_KEY = 'yanmo_ingest_ack';
    var JOBS_API = '/api/documents/import-jobs';

    var timer = null;
    var polling = false;
    var stopped = false;
    var toastEl = null;
    var hideTimer = null;

    function token() {
        try { return sessionStorage.getItem(TOKEN_KEY); } catch (e) { return null; }
    }

    function readAcks() {
        try {
            var raw = localStorage.getItem(ACK_KEY);
            return raw ? (JSON.parse(raw) || {}) : {};
        } catch (e) {
            return {};
        }
    }

    function writeAcks(map) {
        try {
            var keys = Object.keys(map);
            // 只保留最近 100 条，避免 localStorage 无限增长
            if (keys.length > 100) {
                keys.sort(function (a, b) { return map[a] - map[b]; });
                keys.slice(0, keys.length - 100).forEach(function (k) { delete map[k]; });
            }
            localStorage.setItem(ACK_KEY, JSON.stringify(map));
        } catch (e) { /* 隐私模式下写不了也不影响功能 */ }
    }

    function ensureToast() {
        if (!document.body) return null;
        if (toastEl && document.body.contains(toastEl)) return toastEl;

        toastEl = document.createElement('div');
        toastEl.id = 'ingest-toast';
        toastEl.className = 'ingest-toast';
        toastEl.innerHTML = '<span class="msg"></span>'
            + '<a class="act" href="#"></a>'
            + '<button type="button" class="close" aria-label="关闭">×</button>';
        toastEl.querySelector('.close').addEventListener('click', hideToast);
        toastEl.addEventListener('mouseenter', function () { clearTimeout(hideTimer); });
        toastEl.addEventListener('mouseleave', function () { hideTimer = setTimeout(hideToast, 4000); });
        document.body.appendChild(toastEl);
        return toastEl;
    }

    function hideToast() {
        if (toastEl) toastEl.classList.remove('on');
    }

    function showToast(job, count) {
        var el = ensureToast();
        if (!el) return;

        var ok = job.status === 'done';
        el.setAttribute('data-kind', ok ? 'ok' : 'error');
        el.querySelector('.msg').textContent = '《' + (job.title || '未命名') + '》'
            + (count > 1 ? ' 等 ' + count + ' 份' : '')
            + (ok ? '研磨完毕，已入藏' : '已入藏，向量索引未建成');

        var act = el.querySelector('.act');
        act.textContent = ok ? '展卷' : '查看';
        act.setAttribute('href', '/reader/' + job.sourceId);

        el.classList.add('on');
        clearTimeout(hideTimer);
        hideTimer = setTimeout(hideToast, 10000);
    }

    function announce(jobs) {
        var acks = readAcks();
        var fresh = jobs.filter(function (job) {
            return job && job.status && job.status !== 'running' && !acks[job.jobId];
        });
        if (!fresh.length) return;
        fresh.forEach(function (job) { acks[job.jobId] = Date.now(); });
        writeAcks(acks);
        // 服务端按创建时间新→旧返回，所以 fresh[0] 是最新的一份
        showToast(fresh[0], fresh.length);
    }

    function schedule(ms) {
        clearTimeout(timer);
        timer = setTimeout(poll, ms);
    }

    function poll() {
        if (polling || stopped) return;
        var t = token();
        if (!t) return; // 未登录不轮询；登录后整页加载会重新执行本脚本

        polling = true;
        fetch(JOBS_API, {
            headers: { 'Authorization': 'Bearer ' + t },
            cache: 'no-store'
        }).then(function (r) {
            if (r.status === 401 || r.status === 403) {
                stopped = true;
                return null;
            }
            if (!r.ok) throw new Error('http ' + r.status);
            return r.json();
        }).then(function (body) {
            polling = false;
            if (!body || !body.ok) { schedule(12000); return; }

            var jobs = body.data || [];
            announce(jobs);
            document.dispatchEvent(new CustomEvent('yanmo:ingest-jobs', { detail: jobs }));

            var running = jobs.some(function (job) { return job.status === 'running'; });
            schedule(running ? 3000 : 12000);
        }).catch(function () {
            polling = false;
            schedule(12000);
        });
    }

    function kick() {
        stopped = false;
        clearTimeout(timer);
        poll();
    }

    window.YanMoIngest = { kick: kick };

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', kick, { once: true });
    } else {
        kick();
    }
    document.addEventListener('yanmo:page-mounted', kick);
    document.addEventListener('visibilitychange', function () {
        if (!document.hidden) kick();
    });
})();
