/*
 * 温顾（复习页）取数与交互。
 *
 * 数据源：GET /api/cards/due（JWT）+ POST /api/reviews（JWT）。
 * 与旧站 review.html 的差别：旧站把队列直接 tojson 进页面，这里改为前端拉取，
 * 页面本身不含任何卡片内容 —— 页面是公开的，卡片不是。
 *
 * 安全：背面/上下文一律用 textContent 渲染（旧站用 innerHTML，卡片里带 < 就会被执行）。
 */
(function () {
    'use strict';

    var TOKEN_KEY = 'yanmo_token';
    var queue = [];
    var index = 0;
    var elapsed = 0;
    var tick = null;
    var sessionStart = Date.now();
    var sessionTick = null;
    var current = null;

    function token() {
        try { return sessionStorage.getItem(TOKEN_KEY); } catch (e) { return null; }
    }

    function headers(extra) {
        var h = extra || {};
        var t = token();
        if (t) h.Authorization = 'Bearer ' + t;
        return h;
    }

    function api(url, options) {
        options = options || {};
        options.headers = headers(options.headers);
        return fetch(url, options).then(function (r) {
            if (r.status === 401) {
                sessionStorage.removeItem(TOKEN_KEY);
                location.href = '/login';
                throw new Error('unauthorized');
            }
            if (!r.ok) throw new Error(url + ' -> ' + r.status);
            return r.json().then(function (b) { return b.data === undefined ? b : b.data; });
        });
    }

    function fmt(secs) {
        var m = String(Math.floor(secs / 60)).padStart(2, '0');
        var s = String(secs % 60).padStart(2, '0');
        return m + ':' + s;
    }

    function el(id) { return document.getElementById(id); }

    function renderCard() {
        if (index >= queue.length) { showFinish(); return; }
        current = queue[index];

        el('progress-text').textContent = String(index + 1);
        el('progress-bar').style.width = ((index + 1) / queue.length * 100) + '%';
        el('card-subject').textContent = current.subject || '未分类';
        el('card-chapter').textContent = current.chapter ? '#' + current.chapter : '';
        el('card-front').textContent = current.front || '';
        el('card-note').textContent = current.contextSnippet || '';
        el('card-note').style.display = current.contextSnippet ? '' : 'none';

        var answer = el('card-answer');
        answer.textContent = current.back || '';
        answer.style.whiteSpace = 'pre-wrap';

        var back = el('back-to-source');
        if (back) {
            if (current.sourceId) {
                back.href = '/reader/' + current.sourceId;
                back.textContent = '回到原文 · 第 ' + (current.pageNumber || 1) + ' 页 →';
                back.classList.remove('hidden');
            } else {
                back.classList.add('hidden');
            }
        }

        el('prev-time').textContent = '--:--';
        el('insight-input').value = '';
        el('insight-feedback').style.opacity = '0';
        el('action-area').style.display = '';
        el('answer-area').style.display = 'none';
        startTimer();
    }

    function startTimer() {
        clearInterval(tick);
        elapsed = 0;
        renderTimer();
        var timerEl = el('card-timer');
        timerEl.classList.remove('text-seal', 'text-jade');
        timerEl.classList.add('text-ink-dark');
        tick = setInterval(function () {
            elapsed += 1;
            renderTimer();
            if (elapsed > 120) {
                timerEl.classList.remove('text-ink-dark');
                timerEl.classList.add('text-seal');
            }
        }, 1000);
    }

    function renderTimer() { el('card-timer').textContent = fmt(elapsed); }

    function flip() {
        el('action-area').style.display = 'none';
        el('answer-area').style.display = 'flex';
        el('insight-input').focus();
    }

    function autoRating() {
        // 与旧站一致：以 60 秒为基准，用时长隐式折算
        if (elapsed > 120) return 1;
        if (elapsed > 72) return 2;
        if (elapsed > 30) return 3;
        return 4;
    }

    function submit(rating) {
        if (!current) return;
        clearInterval(tick);
        api('/api/reviews', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ cardId: current.id, rating: rating, elapsedMs: elapsed * 1000 })
        }).then(next).catch(function (err) {
            if (err && err.message === 'unauthorized') return;
            // 落库失败不拦着人：先往下走，避免卡死在同一条
            next();
        });
    }

    function next() {
        var card = el('card-element');
        card.style.opacity = '0';
        card.style.transform = 'translateY(15px)';
        index += 1;
        setTimeout(function () {
            renderCard();
            card.style.transition = 'none';
            card.style.transform = 'translateY(-15px)';
            requestAnimationFrame(function () {
                card.style.transition = 'all .5s cubic-bezier(.2,.8,.2,1)';
                card.style.opacity = '1';
                card.style.transform = 'translateY(0)';
            });
        }, 300);
    }

    function showFinish() {
        clearInterval(sessionTick);
        clearInterval(tick);
        el('review-content').classList.add('hidden');
        var finish = el('finish-area');
        finish.classList.remove('hidden');
        finish.style.display = 'flex';
    }

    document.addEventListener('DOMContentLoaded', function () {
        if (!token()) { location.href = '/login'; return; }

        el('flip-btn').addEventListener('click', flip);
        document.querySelectorAll('.rate-btn').forEach(function (btn) {
            btn.addEventListener('click', function () { submit(parseInt(btn.dataset.rating, 10)); });
        });
        el('auto-rate').addEventListener('click', function () { submit(autoRating()); });

        el('insight-input').addEventListener('input', function () {
            el('insight-feedback').style.opacity = this.value.trim() ? '1' : '0';
        });

        document.addEventListener('keydown', function (e) {
            if (e.code !== 'Space' || (e.target.tagName === 'TEXTAREA' || e.target.tagName === 'INPUT')) return;
            e.preventDefault();
            if (el('action-area').style.display !== 'none') flip();
            else submit(autoRating());
        });

        sessionTick = setInterval(function () {
            var secs = Math.floor((Date.now() - sessionStart) / 1000);
            var node = el('session-timer');
            if (node) node.textContent = fmt(secs);
        }, 1000);

        api('/api/cards/due?limit=50').then(function (cards) {
            queue = cards || [];
            el('total-text').textContent = String(queue.length);
            if (!queue.length) { showFinish(); return; }
            renderCard();
        }).catch(function (err) {
            if (err && err.message === 'unauthorized') return;
            el('card-front').textContent = '取卡失败，请稍后重试。';
        });
    });
})();
