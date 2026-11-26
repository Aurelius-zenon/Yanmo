/*
 * 书案（首页）的取数与渲染。
 *
 * 为什么是“壳 + JS 取数”，而不是服务端直出：
 * 页面本身是公开的（无 cookie），真正的数据都在 /api/** 后面由 JWT 保护。
 * 把资料标题、待温故卡片直接渲染进 HTML，就等于绕过了那层鉴权。
 *
 * 依赖：/static/style.css 与 base 片段里的 audioEngine（可能不存在，全部做了保护）。
 */
(function () {
    'use strict';

    var TOKEN_KEY = 'yanmo_token';

    function token() {
        try {
            return sessionStorage.getItem(TOKEN_KEY);
        } catch (e) {
            return null;
        }
    }

    function authHeaders() {
        var t = token();
        return t ? { Authorization: 'Bearer ' + t } : {};
    }

    function getJson(url) {
        return fetch(url, { headers: authHeaders() }).then(function (resp) {
            if (resp.status === 401) {
                sessionStorage.removeItem(TOKEN_KEY);
                window.location.href = '/login';
                throw new Error('unauthorized');
            }
            if (!resp.ok) throw new Error(url + ' -> ' + resp.status);
            return resp.json();
        }).then(function (body) {
            return body && Object.prototype.hasOwnProperty.call(body, 'data') ? body.data : body;
        });
    }

    // 与旧站一致的登出语义：清 token，回登录页
    window.logout = function () {
        sessionStorage.removeItem(TOKEN_KEY);
        window.location.href = '/login';
    };

    // ── 破冰 → 书案 ────────────────────────────────────────────────
    function enterFlow() {
        var starter = document.getElementById('flow-starter');
        var dash = document.getElementById('main-dashboard');
        if (starter) {
            starter.style.transition = 'opacity .6s ease';
            starter.style.opacity = '0';
            setTimeout(function () { starter.remove(); }, 650);
        }
        if (dash) {
            dash.classList.remove('opacity-0', 'scale-95', 'pointer-events-none');
        }
    }

    // ── 专注时长 ───────────────────────────────────────────────────
    function formatMs(ms) {
        var total = Math.max(0, Math.floor(ms / 60000));
        return Math.floor(total / 60) + 'h ' + (total % 60) + 'm';
    }

    function renderFocus(stats) {
        var today = formatMs(stats.todayMs || 0);
        ['today-focus', 'today-focus-card'].forEach(function (id) {
            var el = document.getElementById(id);
            if (el) el.textContent = today;
        });
        var week = document.getElementById('week-focus');
        if (week) week.textContent = formatMs(stats.weekMs || 0);
        var month = document.getElementById('month-focus');
        if (month) month.textContent = formatMs(stats.monthMs || 0);
        var bar = document.getElementById('week-bar');
        if (bar) {
            // 与旧站口径一致：以每周 20 小时为满格
            var pct = Math.min(100, Math.round((stats.weekMs || 0) * 100 / (20 * 3600000)));
            bar.style.width = pct + '%';
        }
    }

    // ── 书库卡片 ───────────────────────────────────────────────────
    function renderShelf(sources) {
        var grid = document.getElementById('library-grid');
        if (!grid) return;
        var ghost = grid.querySelector('.ghost');
        (sources || []).forEach(function (src, i) {
            var seal = i % 2 === 0;
            var a = document.createElement('a');
            a.href = '/reader/' + src.id;
            a.className = 'block group cursor-pointer transition-reader book-card ' + (seal ? 'legendary' : 'epic');
            a.innerHTML =
                '<div class="aspect-[3/4] border bg-paper shadow-sm mb-4 relative overflow-hidden flex items-center justify-center transition-all hover:shadow-md ' +
                (seal ? 'border-seal/30 hover:border-seal' : 'border-jade/30 hover:border-jade') + '">' +
                '<div class="font-serif text-5xl transition-colors ' + (seal ? 'text-seal/20 hover:text-seal' : 'text-jade/20 hover:text-jade') + '">' +
                escapeHtml((src.title || '书').charAt(0)) + '</div>' +
                '<div class="absolute bottom-0 left-0 right-0 h-1 transform scale-x-0 transition-transform origin-left ' + (seal ? 'bg-seal' : 'bg-jade') + '"></div>' +
                '</div>' +
                // 标题用墨色而不是 text-paper：卡片底是 paper-light，浅色字会糊成一片
                '<h3 class="font-serif text-sm font-bold text-ink-dark truncate">' + escapeHtml(src.title || '未命名') + '</h3>' +
                '<p class="font-sans text-xs text-ink-light mt-1">' + escapeHtml(src.subject || '未分类') + ' · ' + (src.pageCount || 0) + '页</p>';
            grid.insertBefore(a, ghost);
        });
    }

    // ── 悬浮词条矩阵 ───────────────────────────────────────────────
    function renderFloatingTitles(sources, due) {
        var deep = document.getElementById('floating-titles-deep');
        var near = document.getElementById('floating-titles-near');
        if (!deep || !near) return;

        var tracks = [5, 10, 15, 20, 25, 75, 80, 85, 90, 95].sort(function () { return Math.random() - 0.5; });
        var duration = 25;

        (sources || []).forEach(function (src, i) {
            var el = document.createElement('div');
            el.className = 'floating-title title-large';
            el.textContent = src.title || '';
            el.addEventListener('click', function () { window.location.href = '/reader/' + src.id; });
            el.style.left = (tracks.pop() || (10 + Math.random() * 80)) + '%';
            el.style.animationDuration = duration + 's';
            el.style.animationDelay = (i * (duration / Math.max(1, sources.length))) + 's';
            deep.appendChild(el);
        });

        (due || []).forEach(function (card, i) {
            var el = document.createElement('div');
            el.className = 'floating-title title-small';
            el.textContent = card.front || '';
            el.addEventListener('click', function () { window.location.href = '/review'; });
            el.style.left = (tracks.pop() || (10 + Math.random() * 80)) + '%';
            el.style.animationDuration = duration + 's';
            el.style.animationDelay = (i * (duration / Math.max(1, due.length)) + duration / 2) + 's';
            near.appendChild(el);
        });
    }

    function renderDueSummary(due) {
        var el = document.getElementById('due-summary');
        if (!el) return;
        var list = due || [];
        if (!list.length) {
            el.textContent = '暂无待温故之帖，可自由研读新卷。';
            return;
        }
        var subjects = [];
        list.forEach(function (c) {
            if (c.subject && subjects.indexOf(c.subject) === -1) subjects.push(c.subject);
        });
        el.textContent = '今日尚有 ' + list.length + ' 帖待温故。' + (subjects.length ? '涉及：' + subjects.join('、') + '。' : '');
    }

    function escapeHtml(value) {
        return String(value == null ? '' : value)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }

    // ── 书库抽屉 ───────────────────────────────────────────────────
    function initDrawer() {
        var open = false;
        var drawer = document.getElementById('library-drawer');
        var handle = document.getElementById('library-handle');
        var desk = document.getElementById('desk-center');
        var arrowL = document.getElementById('library-arrow');
        var arrowR = document.getElementById('library-arrow-right');
        if (!drawer || !handle) return;

        handle.addEventListener('click', function () {
            open = !open;
            if (open) {
                drawer.classList.remove('translate-y-[calc(100%-3rem)]');
                drawer.classList.add('translate-y-0', 'shadow-[0_-20px_40px_rgba(0,0,0,0.05)]');
                if (arrowL) arrowL.classList.add('rotate-180');
                if (arrowR) arrowR.classList.add('rotate-180');
                if (desk) { desk.style.transform = 'translateY(-10vh) scale(0.95)'; desk.style.opacity = '0.3'; }
            } else {
                drawer.classList.add('translate-y-[calc(100%-3rem)]');
                drawer.classList.remove('translate-y-0', 'shadow-[0_-20px_40px_rgba(0,0,0,0.05)]');
                if (arrowL) arrowL.classList.remove('rotate-180');
                if (arrowR) arrowR.classList.remove('rotate-180');
                if (desk) { desk.style.transform = 'translateY(0) scale(1)'; desk.style.opacity = '1'; }
            }
        });
    }

    // ── 燃香计时（本轮只做显示，不落库）─────────────────────────────
    function initTimer() {
        var menu = document.getElementById('timer-menu');
        var timer = document.getElementById('zen-timer');
        var text = document.getElementById('timer-text');
        var icon = document.getElementById('timer-icon');
        var stopBtn = document.getElementById('stop-timer-btn');
        var interval = null;
        var left = 0;

        function tick() {
            left -= 1;
            if (left <= 0) { stop(true); return; }
            var m = String(Math.floor(left / 60)).padStart(2, '0');
            var s = String(left % 60).padStart(2, '0');
            if (text) text.textContent = '燃香 (' + m + ':' + s + ')';
        }

        function stop(completed) {
            clearInterval(interval);
            interval = null;
            if (text) text.textContent = completed ? '香尽回神' : '已掐断';
            if (icon) icon.classList.remove('animate-pulse');
            if (stopBtn) stopBtn.classList.add('hidden');
            setTimeout(function () { if (!interval && text) text.textContent = '点香 (时辰)'; }, 3000);
        }

        function start(minutes) {
            if (!minutes || minutes <= 0) return;
            if (menu) menu.classList.add('hidden');
            if (stopBtn) stopBtn.classList.remove('hidden');
            if (icon) icon.classList.add('animate-pulse');
            clearInterval(interval);
            left = minutes * 60;
            interval = setInterval(tick, 1000);
            if (text) text.textContent = '燃香 (' + String(minutes).padStart(2, '0') + ':00)';
        }

        if (timer) timer.addEventListener('click', function () { if (menu) menu.classList.toggle('hidden'); });
        document.querySelectorAll('.timer-start').forEach(function (btn) {
            btn.addEventListener('click', function () { start(parseInt(btn.dataset.minutes, 10)); });
        });
        var custom = document.getElementById('custom-timer-btn');
        if (custom) custom.addEventListener('click', function () {
            start(parseInt(document.getElementById('custom-time-input').value, 10));
        });
        if (stopBtn) stopBtn.addEventListener('click', function () { stop(false); });
    }

    // ── 音频按钮（引擎没有曲目时静默）───────────────────────────────
    function initAudioButtons() {
        var play = document.getElementById('audio-play-btn');
        var next = document.getElementById('audio-next-btn');
        var like = document.getElementById('btn-rate-like');
        var dislike = document.getElementById('btn-rate-dislike');
        function engine() { return window.audioEngine; }
        if (play) play.addEventListener('click', function () { if (engine()) engine().togglePlay(); });
        if (next) next.addEventListener('click', function () { if (engine()) engine().playNext(true); });
        if (like) like.addEventListener('click', function () {
            var e = engine();
            if (e && e.getCurrentTrack && e.getCurrentTrack()) e.saveRating(e.getCurrentTrack().src, 'like');
        });
        if (dislike) dislike.addEventListener('click', function () {
            var e = engine();
            if (!e) return;
            if (e.getCurrentTrack && e.getCurrentTrack()) e.saveRating(e.getCurrentTrack().src, 'dislike');
            if (e.playNext) e.playNext(true);
        });
    }

    // ── 生辰 ───────────────────────────────────────────────────────
    function initBirthday() {
        var mm = document.getElementById('bday-mm');
        var dd = document.getElementById('bday-dd');
        if (!mm || !dd) return;
        var saved = localStorage.getItem('yanmo_birthday');
        if (saved && saved.length >= 10) {
            mm.value = saved.substring(5, 7);
            dd.value = saved.substring(8, 10);
        }
        function save() {
            var m = mm.value.replace(/\D/g, '').padStart(2, '0');
            var d = dd.value.replace(/\D/g, '').padStart(2, '0');
            if (m && d) localStorage.setItem('yanmo_birthday', '2000-' + m + '-' + d);
        }
        mm.addEventListener('change', save);
        dd.addEventListener('change', save);
    }

    document.addEventListener('DOMContentLoaded', function () {
        if (!token()) {
            window.location.href = '/login';
            return;
        }
        var enter = document.getElementById('enter-flow');
        if (enter) enter.addEventListener('click', enterFlow);

        initDrawer();
        initTimer();
        initAudioButtons();
        initBirthday();

        getJson('/api/documents').then(function (sources) {
            renderShelf(sources);
            return getJson('/api/cards/due?limit=50').then(function (due) {
                renderFloatingTitles(sources, due);
                renderDueSummary(due);
            });
        }).catch(function (err) {
            if (err && err.message === 'unauthorized') return;
            var summary = document.getElementById('due-summary');
            if (summary) summary.textContent = '案卷读取失败，请稍后重试。';
        });

        getJson('/api/focus/stats').then(renderFocus).catch(function () { /* 统计失败不影响书案 */ });
    });
})();
