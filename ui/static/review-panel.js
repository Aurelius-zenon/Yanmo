/*
 * review-panel.js —— 复习页逻辑（Java BFF 版本）
 *
 * 职责：
 *   1. 拉取到期卡片  GET /api/cards/due?limit=50
 *   2. 逐张展示：正面 → 点击“显示答案”翻面 → 选评分（Again/Hard/Good/Easy）
 *   3. 提交评分    POST /api/reviews { cardId, rating, elapsedMs }
 *   4. 队列为空 → 完成页
 *
 * 与 reader-panel.js 的契约一致：
 *   - JWT 存在 sessionStorage.yanmo_token
 *   - 401/403 → 清 token 跳 /login
 *
 * 为什么不在服务端渲染队列？
 *   这是“SSR 壳 + 无状态 JWT API”模式的一部分：HTML 只是壳，数据由 JS 拉。
 *   好处是页面本身可以放在 permitAll 的开放链里（不含敏感数据），
 *   真正的鉴权发生在 JS 调 /api/** 的那一刻。
 */
(function () {
    'use strict';

    var API_DUE = '/api/cards/due?limit=50';
    var API_REVIEW = '/api/reviews';

    // 评分标签：与 ReviewRequest 的 rating 取值对齐（1=Again … 4=Easy）
    var RATINGS = [
        { value: 1, label: '忘记', hint: 'Again' },
        { value: 2, label: '困难', hint: 'Hard' },
        { value: 3, label: '良好', hint: 'Good' },
        { value: 4, label: '简单', hint: 'Easy' }
    ];

    var queue = [];      // CardView 数组
    var index = 0;       // 当前卡片下标
    var shownAt = 0;     // 当前卡片正面展示的时间戳（用于算 elapsedMs）
    var reviewedCount = 0;

    function token() {
        return sessionStorage.getItem('yanmo_token');
    }

    function authHeaders() {
        return { 'Authorization': 'Bearer ' + token() };
    }

    // 统一的 401 处理：任何受保护接口返回未授权，都清 token 跳登录
    function handleAuthFailure(status) {
        if (status === 401 || status === 403) {
            sessionStorage.removeItem('yanmo_token');
            location.href = '/login';
            return true;
        }
        return false;
    }

    function el(id) { return document.getElementById(id); }

    function fmtElapsed(ms) {
        var s = Math.round(ms / 1000);
        return s < 60 ? s + ' 秒' : Math.floor(s / 60) + ' 分 ' + (s % 60) + ' 秒';
    }

    // 拉取到期队列
    function loadQueue() {
        el('review-status').textContent = '正在加载今日复习…';
        fetch(API_DUE, { headers: authHeaders() })
            .then(function (r) {
                if (handleAuthFailure(r.status)) return null;
                return r.json();
            })
            .then(function (j) {
                if (!j) return;
                queue = (j && j.ok && Array.isArray(j.data)) ? j.data : [];
                index = 0;
                reviewedCount = 0;
                if (queue.length === 0) {
                    showFinish('今天没有到期卡片，去学新东西吧 🎉');
                } else {
                    renderProgress();
                    showCard();
                }
            })
            .catch(function () {
                el('review-status').textContent = '加载失败，请刷新重试';
            });
    }

    function renderProgress() {
        el('review-progress').textContent =
            '第 ' + (index + 1) + ' / ' + queue.length + ' 张　·　已复习 ' + reviewedCount;
    }

    // 展示当前卡片的正面
    function showCard() {
        var card = queue[index];
        shownAt = Date.now();
        el('review-status').textContent = '';

        var chapter = card.chapter ? card.chapter : '卡片';
        var subject = card.subject ? card.subject : '';
        var tag = subject ? (subject + ' · ' + chapter) : chapter;

        el('review-tag').textContent = tag;
        el('review-front-text').textContent = card.front || '（无正面）';
        el('review-back-text').textContent = card.back || '（无背面）';
        el('review-context').textContent = card.contextSnippet || '';
        el('review-context').style.display = card.contextSnippet ? 'block' : 'none';

        // 卡片 → 原文：sourceId 由 Java CardView 带出，缺省（0/空）时隐藏链接，
        // 避免跳到 /reader/0 这种必然 404 的地址。
        var srcLink = el('review-source-link');
        if (srcLink) {
            var sid = Number(card.sourceId);
            if (sid > 0) {
                srcLink.href = '/reader/' + sid;
                srcLink.textContent = card.pageNumber
                    ? '回到原文 · 第 ' + card.pageNumber + ' 页 →'
                    : '回到原文 →';
                srcLink.style.display = 'inline-block';
            } else {
                srcLink.style.display = 'none';
            }
        }

        // 重置为“只看正面”状态
        el('review-front').style.display = 'block';
        el('review-back').style.display = 'none';
        el('review-rating-row').style.display = 'none';
        el('review-flip-btn').style.display = 'inline-block';
        el('review-flip-btn').textContent = '显示答案';
        el('review-elapsed').textContent = '';
    }

    // 翻面：显示背面 + 评分按钮
    function flipCard() {
        var elapsed = Date.now() - shownAt;
        el('review-front').style.display = 'none';
        el('review-back').style.display = 'block';
        el('review-rating-row').style.display = 'flex';
        el('review-flip-btn').style.display = 'none';
        el('review-elapsed').textContent = '用时 ' + fmtElapsed(elapsed);
    }

    // 提交评分并推进到下一张
    function rate(rating) {
        var card = queue[index];
        var elapsed = Date.now() - shownAt;
        var body = JSON.stringify({ cardId: card.id, rating: rating, elapsedMs: elapsed });

        fetch(API_REVIEW, {
            method: 'POST',
            headers: Object.assign({ 'Content-Type': 'application/json' }, authHeaders()),
            body: body
        }).then(function (r) {
            if (handleAuthFailure(r.status)) return null;
            return r.json();
        }).then(function (j) {
            reviewedCount++;
            index++;
            if (index >= queue.length) {
                showFinish('今日复习完成！共复习 ' + reviewedCount + ' 张 ✅');
            } else {
                renderProgress();
                showCard();
            }
        }).catch(function () {
            el('review-status').textContent = '提交评分失败，请重试';
        });
    }

    function showFinish(msg) {
        el('review-card').style.display = 'none';
        el('review-progress').textContent = '';
        el('review-finish').style.display = 'block';
        el('review-finish-msg').textContent = msg;
    }

    function init() {
        if (!token()) { location.href = '/login'; return; }

        // 退出按钮
        var logout = el('review-logout');
        if (logout) logout.addEventListener('click', function () {
            sessionStorage.removeItem('yanmo_token');
            location.href = '/login';
        });

        // 显示答案按钮
        el('review-flip-btn').addEventListener('click', flipCard);

        // 动态生成 4 个评分按钮（与 RATINGS 数组对齐，改取值只改一处）
        var row = el('review-rating-row');
        RATINGS.forEach(function (r) {
            var btn = document.createElement('button');
            btn.type = 'button';
            btn.className = 'rating-btn';
            btn.innerHTML = '<strong>' + r.label + '</strong><span>' + r.hint + '</span>';
            btn.setAttribute('data-rating', r.value);
            btn.addEventListener('click', function () { rate(r.value); });
            row.appendChild(btn);
        });

        loadQueue();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
