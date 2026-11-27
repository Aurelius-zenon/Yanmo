/*
 * drill-page.js —— 中盘 · 专项对弈（沿用旧站水墨暗色版式）
 *
 * 与旧站 drill.html 的区别只有数据来源：
 *   旧：8 道写死的样板题 + 控制台里的模拟评分；
 *   新：GET /api/cards/due 取真实到期卡，翻页时按用时隐式判定，
 *       再 POST /api/reviews 写回 FSRS。界面结构、文案、动画一概不动。
 *
 * 隐式判定（沿用旧站口径，以 30 秒为基准）：
 *   < 15s → 透彻(4) ；< 45s → 尚可(3) ；否则 → 生疏(2)
 */
(function () {
    'use strict';

    var TOKEN_KEY = 'yanmo_token';
    var ACOPT = window.YanMoPage ? { signal: window.YanMoPage.signal } : undefined;

    var token = null;
    try { token = sessionStorage.getItem(TOKEN_KEY); } catch (e) { token = null; }
    if (!token) { location.href = '/login'; return; }

    var LIMIT = 10;
    var BASELINE_SECONDS = 30;

    var cards = [];
    var currentIndex = 0;
    var sessionStartTime = 0;
    var cardStartTime = 0;
    var sessionInterval = null;
    var submitting = false;
    var finished = false;

    function el(id) { return document.getElementById(id); }

    function api(url, options) {
        options = options || {};
        options.headers = options.headers || {};
        options.headers.Authorization = 'Bearer ' + token;
        return fetch(url, options).then(function (r) {
            if (r.status === 401 || r.status === 403) {
                sessionStorage.removeItem(TOKEN_KEY);
                location.href = '/login';
                throw new Error('unauthorized');
            }
            if (!r.ok) throw new Error(url + ' -> ' + r.status);
            return r.json();
        }).then(function (b) {
            return b && b.data !== undefined ? b.data : b;
        });
    }

    function formatTime(seconds) {
        var m = Math.floor(seconds / 60);
        var s = seconds % 60;
        return ('0' + m).slice(-2) + ':' + ('0' + s).slice(-2);
    }

    function startTimers() {
        sessionStartTime = Date.now();
        cardStartTime = Date.now();
        stopTimers();
        sessionInterval = setInterval(function () {
            var now = Date.now();
            var cardEl = el('card-timer');
            if (cardEl) cardEl.textContent = formatTime(Math.floor((now - cardStartTime) / 1000));
            var sessionEl = el('session-timer');
            if (sessionEl) sessionEl.textContent = formatTime(Math.floor((now - sessionStartTime) / 1000));
        }, 1000);
    }

    function stopTimers() {
        if (sessionInterval) {
            clearInterval(sessionInterval);
            sessionInterval = null;
        }
    }

    function renderMarkdown(host, text) {
        host.innerHTML = '';
        if (window.renderInkMarkdown) {
            host.appendChild(window.renderInkMarkdown(text || ''));
        } else {
            host.textContent = text || '';
        }
    }

    function renderCard() {
        var card = cards[currentIndex];
        if (!card) return;

        submitting = false;
        finished = false;

        el('drill-status').textContent = '本局对弈中';
        el('drill-question').textContent = card.front || '（本题没有题干）';

        // 破局提示：优先用摘录上下文，没有就回落到出处
        var tip = card.contextSnippet || '';
        if (!tip && (card.sourceTitle || card.chapter)) {
            tip = '出自《' + (card.sourceTitle || '本篇') + '》' + (card.chapter ? ' · ' + card.chapter : '') + '。';
        }
        if (!tip) tip = '静心读题，先在脑海里过一遍，再落子看答案。';
        el('drill-tip').textContent = '破局提示：' + tip;

        renderMarkdown(el('drill-answer-body'), card.back);

        el('drill-answer').classList.add('hidden');
        el('drill-reveal-wrap').classList.remove('hidden');
        el('drill-empty-actions').classList.add('hidden');

        // 剩余题数
        el('remaining-count').textContent = String(cards.length - currentIndex);

        // 重置单题题目计时
        cardStartTime = Date.now();

        var answerArea = el('drill-answer');
        answerArea.classList.remove('animate-[fadeIn_0.5s_ease-out]');
        void answerArea.offsetWidth;
        answerArea.classList.add('animate-[fadeIn_0.5s_ease-out]');
    }

    function revealAnswer() {
        if (!cards.length) return;
        el('drill-reveal-wrap').classList.add('hidden');
        el('drill-answer').classList.remove('hidden');
    }

    /** 隐式评分：沿用旧站「按用时判三档」的口径，映射到 FSRS 4 / 3 / 2。 */
    function submitImplicitRating() {
        var card = cards[currentIndex];
        if (!card || submitting) return;
        submitting = true;

        var elapsedMs = Date.now() - cardStartTime;
        var seconds = Math.floor(elapsedMs / 1000);
        var rating;
        if (seconds < BASELINE_SECONDS * 0.5) rating = 4;       // 透彻
        else if (seconds < BASELINE_SECONDS * 1.5) rating = 3;  // 尚可
        else rating = 2;                                        // 生疏

        api('/api/reviews', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ cardId: card.id, rating: rating, elapsedMs: elapsedMs })
        }).catch(function () {
            // 记不上也不打断对弈，本地继续；下次到期会再出现
        });
    }

    function exitToHome() {
        stopTimers();
        document.body.classList.add('exhale-to-light');
        document.body.classList.add('pillow-pause');
        setTimeout(function () {
            if (window.YanMoSPA) window.YanMoSPA.navigate('/', true);
            else window.location.href = '/';
        }, 800);
    }

    function nextCard() {
        if (finished || !cards.length) return;
        finished = true;

        submitImplicitRating();

        if (currentIndex >= cards.length - 1) {
            exitToHome();
            return;
        }

        var cardEl = document.querySelector('.zen-card');

        // 卡片退场向左漂移并淡出（沿用旧站 ink-exit 时序）
        cardEl.style.transition = 'transform var(--dur-flow) var(--ease-ink-exit), opacity var(--dur-flow) var(--ease-ink-exit)';
        cardEl.style.transform = 'translateX(-20px) scale(0.98)';
        cardEl.style.opacity = '0';

        setTimeout(function () {
            currentIndex += 1;
            renderCard();

            // 从右侧不可见处进场，带落点物理感
            cardEl.style.transition = 'none';
            cardEl.style.transform = 'translateX(20px) scale(0.98)';
            void cardEl.offsetWidth;
            cardEl.style.transition = 'transform var(--dur-flow) var(--ease-spring-settle), opacity var(--dur-flow) var(--ease-ink-drop)';
            cardEl.style.transform = 'translateX(0) scale(1)';
            cardEl.style.opacity = '1';
        }, 400);
    }

    function showEmpty(title, tip, status) {
        stopTimers();
        el('drill-status').textContent = status || '案头清净';
        el('drill-question').textContent = title;
        el('drill-tip').textContent = tip;
        el('drill-answer').classList.add('hidden');
        el('drill-reveal-wrap').classList.add('hidden');
        el('drill-empty-actions').classList.remove('hidden');
        el('remaining-count').textContent = '0';
        el('session-timer').textContent = '00:00';
        el('card-timer').textContent = '00:00';
    }

    function bindExit() {
        var exitLink = el('drill-exit');
        if (!exitLink) return;
        exitLink.addEventListener('click', function (e) {
            e.preventDefault();
            exitToHome();
        }, ACOPT);
    }

    function bindKeys() {
        document.addEventListener('keydown', function (e) {
            if (e.code !== 'Space') return;
            if (e.target && e.target.matches && e.target.matches('input, textarea')) return;
            e.preventDefault();
            var revealWrap = el('drill-reveal-wrap');
            var answer = el('drill-answer');
            if (revealWrap && !revealWrap.classList.contains('hidden')) {
                revealAnswer();
            } else if (answer && !answer.classList.contains('hidden')) {
                nextCard();
            }
        }, ACOPT);
    }

    function boot() {
        bindExit();
        bindKeys();

        // 供内联 onclick 调用，保持旧模板的写法
        window.revealDrillAnswer = revealAnswer;
        window.nextDrillCard = nextCard;

        api('/api/cards/due?limit=' + LIMIT).then(function (list) {
            cards = (list || []).filter(function (c) { return c && c.id != null && (c.front || c.back); });
            currentIndex = 0;
            if (!cards.length) {
                showEmpty('案头清净。', '今日无待弈之局，宜展新卷，或温故旧帖。');
                return;
            }
            el('remaining-count').textContent = String(cards.length);
            renderCard();
            startTimers();
        }).catch(function (err) {
            if (err && err.message === 'unauthorized') return;
            showEmpty('取题失败。', '案卷一时未能展开，请稍后刷新再试。', '未能取题');
        });
    }

    if (window.YanMoPage) {
        window.YanMoPage.onLeave(stopTimers);
        window.YanMoPage.ready(boot);
    } else if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', boot);
    } else {
        boot();
    }
})();
