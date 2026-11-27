/*
 * 温顾（复习页）取数与交互 —— 设计稿「两种卡，各说各的」。
 *
 * 数据源：GET /api/cards/due（JWT）+ POST /api/reviews（JWT）。
 * 正面只放原句/问题；背面按卡型分别渲染：
 *   - 摘录卡：原文（context / back 的引用行）+ 我的批注；
 *   - 辩析卡：问 1 / 答 1 交替的完整对话；
 *   - 其他：markdown 原文。
 *
 * 收匣：卡片右上角「藏 / 删」，只看收藏筛选，废纸篓由 trash-ui.js 统一处理。
 * 安全：所有文本用 textContent 写入；只有 markdown 渲染器（已转义）用 innerHTML。
 */
(function () {
    'use strict';

    var ACOPT = window.YanMoPage ? { signal: window.YanMoPage.signal } : undefined;

    var TOKEN_KEY = 'yanmo_token';
    var cards = [];
    var index = 0;
    var favOnly = false;
    var elapsed = 0;
    var tick = null;
    var sessionStart = Date.now();
    var sessionTick = null;
    var current = null;
    var flipped = false;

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

    function el(id) { return document.getElementById(id); }

    function fmt(secs) {
        var m = String(Math.floor(secs / 60)).padStart(2, '0');
        var s = String(secs % 60).padStart(2, '0');
        return m + ':' + s;
    }

    function visibleCards() {
        return favOnly ? cards.filter(function (c) { return c.favorite; }) : cards;
    }

    /* ---------- 背面渲染 ---------- */

    function addRow(host, cls, label, text) {
        var row = document.createElement('div');
        row.className = 'row' + (cls === 'a' ? ' a' : '');
        row.style.whiteSpace = 'pre-wrap';
        if (label) {
            var tag = document.createElement('span');
            tag.className = cls;
            tag.textContent = label;
            row.appendChild(tag);
        }
        if (text) row.appendChild(document.createTextNode(text));
        host.appendChild(row);
        return row;
    }

    function addMarkdown(host, text, into) {
        var target = into || host;
        if (window.renderInkMarkdown) {
            target.appendChild(window.renderInkMarkdown(text || ''));
        } else {
            var div = document.createElement('div');
            div.style.whiteSpace = 'pre-wrap';
            div.textContent = text || '';
            target.appendChild(div);
        }
    }

    /** 摘录卡：back 形如「> 原文 / 出处：… / 批注：…」。 */
    function renderExcerptBack(host, card) {
        var raw = String(card.back || '');
        var quotes = [];
        var notes = [];
        raw.split(/\r?\n/).forEach(function (line) {
            var s = line.trim();
            if (!s) return;
            if (s.charAt(0) === '>') { quotes.push(s.replace(/^>\s?/, '')); return; }
            if (s.indexOf('批注：') === 0) { notes.push(s.slice(3)); return; }
            if (s.indexOf('出处：') === 0) return;
            notes.push(s);
        });

        var snippet = String(card.contextSnippet || '').trim();
        if (quotes.length) {
            addRow(host, 'q', '原文：', quotes.join('\n'));
        } else if (snippet && snippet !== raw) {
            addRow(host, 'q', '原文：', snippet);
        }
        if (notes.length) {
            addRow(host, 'a', '批注：', notes.join('\n'));
        }
        if (!quotes.length && !notes.length && raw) {
            addMarkdown(host, raw);
        }
    }

    /** 辩析卡：back 形如「**问 1**：… / **答 1**：…」。 */
    function renderDialogueBack(host, raw) {
        var matched = false;
        var last = null;
        String(raw || '').split(/\r?\n/).forEach(function (line) {
            var s = line.trim();
            if (!s) return;
            var q = s.match(/^\*\*问\s*(\d+)\*\*[：:]\s*([\s\S]*)$/);
            if (q) {
                last = addRow(host, 'q', '问 ' + q[1] + '：', q[2]);
                matched = true;
                return;
            }
            var a = s.match(/^\*\*答\s*(\d+)\*\*[：:]\s*([\s\S]*)$/);
            if (a) {
                last = addRow(host, 'a', '答 ' + a[1] + '：', a[2]);
                matched = true;
                return;
            }
            if (last) last.appendChild(document.createTextNode('\n' + s));
        });
        return matched;
    }

    function typeLabel(type) {
        return { feynman: '辩析', excerpt: '摘录', note: '笔记', polya: '解题' }[type] || '卡片';
    }

    function paintTags(label, jade) {
        ['card-type-tag', 'card-type-tag-back'].forEach(function (id) {
            var n = el(id);
            if (!n) return;
            n.textContent = label;
            n.className = 'rv-tag' + (jade ? ' jade' : '');
        });
        ['card-subject', 'card-subject-back'].forEach(function (id) {
            var n = el(id);
            if (n) n.textContent = current.subject || '未分类';
        });
        var sub = (current.sourceTitle || '未归类') + ' · 第 ' + (current.pageNumber || 1) + ' 页';
        ['card-sub', 'card-sub-back'].forEach(function (id) {
            var n = el(id);
            if (n) n.textContent = sub;
        });
    }

    function setStageVisible(visible) {
        var stage = el('rv-stage');
        if (stage) stage.style.display = visible ? 'flex' : 'none';
        el('action-area').style.display = visible ? '' : 'none';
        if (!visible) el('rating-area').style.display = 'none';
    }

    function renderCard() {
        var list = visibleCards();
        el('total-text').textContent = String(cards.length);
        el('due-count').textContent = Math.max(0, list.length - index) + ' 帖待温顾';

        if (!list.length) {
            setStageVisible(false);
            var empty = el('filter-empty');
            if (empty) {
                empty.hidden = false;
                empty.textContent = cards.length
                    ? '当前筛选下暂无收藏，取消筛选可继续温顾。'
                    : '今日已无待温顾之帖。';
            }
            if (!cards.length) showFinish();
            return;
        }
        if (index >= list.length) { showFinish(); return; }

        current = list[index];
        el('progress-text').textContent = String(index + 1);

        paintTags(typeLabel(current.cardType), current.cardType === 'feynman');

        var front = el('card-front');
        front.textContent = current.front || '';

        var answer = el('card-answer');
        answer.innerHTML = '';
        var jade = current.cardType === 'feynman';
        var rendered = false;
        if (jade) rendered = renderDialogueBack(answer, current.back);
        if (!rendered) renderExcerptBack(answer, current);

        var cite = el('card-cite');
        cite.textContent = '《' + (current.sourceTitle || '本篇') + '》第 '
            + (current.pageNumber || 1) + ' 页 · ' + typeLabel(current.cardType);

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

        var flipEl = el('card-flip');
        if (flipEl) flipEl.classList.remove('flipped');
        flipped = false;
        setStageVisible(true);
        el('filter-empty').hidden = true;
        el('action-area').style.display = '';
        el('rating-area').style.display = 'none';

        el('prev-time').textContent = '--:--';
        el('insight-input').value = '';
        el('insight-feedback').style.opacity = '0';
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
        if (!current || flipped) return;
        flipped = true;
        el('card-flip').classList.add('flipped');
        el('action-area').style.display = 'none';
        el('rating-area').style.display = 'flex';
    }

    function autoRating() {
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
        index += 1;
        renderCard();
    }

    function showFinish() {
        clearInterval(sessionTick);
        clearInterval(tick);
        el('progress-text').textContent = String(cards.length);
        el('review-content').classList.add('hidden');
        var finish = el('finish-area');
        finish.classList.remove('hidden');
        finish.style.display = 'flex';
    }

    function showContent() {
        var finish = el('finish-area');
        finish.classList.add('hidden');
        finish.style.display = 'none';
        el('review-content').classList.remove('hidden');
    }

    /* ---------- 收匣：藏 / 删 ---------- */

    function toggleFav() {
        if (!current) return;
        var nextFav = !current.favorite;
        api('/api/cards/' + current.id + '/favorite', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ favorite: nextFav })
        }).then(function () {
            current.favorite = nextFav;
            for (var i = 0; i < cards.length; i++) {
                if (cards[i].id === current.id) cards[i].favorite = nextFav;
            }
            if (window.YanMoTrash) {
                window.YanMoTrash.toastUndo(nextFav ? '已收藏此卡' : '已取消收藏', '知道了', null);
            }
            if (favOnly && !nextFav) renderCard();
        }).catch(function (err) {
            if (err && err.message === 'unauthorized') return;
            if (window.YanMoTrash) window.YanMoTrash.toastUndo('收藏失败，请稍后重试', '', null);
        });
    }

    function deleteCurrent() {
        if (!current || !window.YanMoTrash) return;
        var card = current;
        var pos = cards.indexOf(card);
        var short = String(card.front || '').slice(0, 16);
        window.YanMoTrash.askConfirm('移入废纸篓？',
            '「' + short + '…」将离开今日队列，30 天内可从废纸篓还回。', function () {
                api('/api/cards/' + card.id, { method: 'DELETE' }).then(function () {
                    cards.splice(pos, 1);
                    window.YanMoTrash.refresh();
                    renderCard();
                    window.YanMoTrash.toastUndo('已移入废纸篓', '撤销', function () {
                        api('/api/cards/' + card.id + '/restore', { method: 'POST' }).then(function () {
                            cards.splice(pos, 0, card);
                            showContent();
                            index = Math.min(index, Math.max(0, visibleCards().length - 1));
                            renderCard();
                            window.YanMoTrash.refresh();
                        }).catch(function () { /* 失败保持删除态 */ });
                    });
                }).catch(function (err) {
                    if (err && err.message === 'unauthorized') return;
                    window.YanMoTrash.toastUndo('删除失败，请稍后重试', '', null);
                });
            });
    }

    /* ---------- 初始化 ---------- */

    function initReview() {
        if (!token()) { location.href = '/login'; return; }

        el('flip-btn').addEventListener('click', flip);
        el('card-flip').addEventListener('click', function (e) {
            var btn = e.target.closest('.stamp-btn');
            if (btn) {
                e.stopPropagation();
                if (btn.dataset.act === 'fav') toggleFav();
                else deleteCurrent();
                return;
            }
            if (!flipped) flip();
        });

        var favBtn = el('fav-filter');
        if (favBtn) {
            favBtn.addEventListener('click', function () {
                favOnly = !favOnly;
                favBtn.classList.toggle('on', favOnly);
                index = 0;
                renderCard();
            });
        }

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
            if (!flipped) flip();
            else submit(autoRating());
        }, ACOPT);

        sessionTick = setInterval(function () {
            var secs = Math.floor((Date.now() - sessionStart) / 1000);
            var node = el('session-timer');
            if (node) node.textContent = fmt(secs);
        }, 1000);

        api('/api/cards/due?limit=50').then(function (list) {
            cards = list || [];
            el('total-text').textContent = String(cards.length);
            if (!cards.length) { showFinish(); return; }
            renderCard();
        }).catch(function (err) {
            if (err && err.message === 'unauthorized') return;
            el('card-front').textContent = '取卡失败，请稍后重试。';
        });
    }

    // 离开温顾页：停掉两张计时器，否则旧定时器会继续操作已销毁的 DOM
    if (window.YanMoPage) {
        window.YanMoPage.onLeave(function () {
            if (tick) { clearInterval(tick); tick = null; }
            if (sessionTick) { clearInterval(sessionTick); sessionTick = null; }
        });
        window.YanMoPage.ready(initReview);
    } else if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', initReview);
    } else {
        initReview();
    }

    /** 废纸篓里还回卡片后，重新取一次今日队列。 */
    window.onTrashRestored = function (kind) {
        if (kind !== 'cards') return;
        api('/api/cards/due?limit=50').then(function (list) {
            cards = list || [];
            index = 0;
            showContent();
            el('total-text').textContent = String(cards.length);
            if (!cards.length) { showFinish(); return; }
            renderCard();
        }).catch(function () { /* 忽略 */ });
    };
})();
