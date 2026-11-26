/*
 * reader-doc.js —— 阅读页正文逻辑（Java BFF 版，水墨版 UI）
 *
 * 职责：
 *   1. 校验 JWT（无 token → /login）
 *   2. GET /api/documents/{id}/text 拉正文，按空行切块渲染
 *   3. 用标题行（# / ## ...）生成左侧「骨架导图」，点击滚动定位
 *   4. 卷内寻章：在已加载正文里做前端检索（真实数据，不再演示假结果）
 *   5. 选中正文 → 右侧「案文」摘录
 *
 * 为什么检索放在前端？
 *   Java 侧目前只暴露「整篇 / 单页正文」一个接口，没有 FTS 检索端点。
 *   与其像旧模板那样用 800ms 定时器伪造两条命中，不如直接在已加载文本上找，
 *   结果真实、零额外接口；等哪天有 /api/search 再替换本文件即可。
 */
(function () {
    'use strict';

    var token = sessionStorage.getItem('yanmo_token');
    if (!token) { location.href = '/login'; return; }

    var sourceId = document.body.dataset.sourceId;
    var blocks = [];   // { el, text }

    function el(id) { return document.getElementById(id); }

    function authFetch(url) {
        return fetch(url, { headers: { 'Authorization': 'Bearer ' + token } }).then(function (r) {
            if (r.status === 401 || r.status === 403) {
                sessionStorage.removeItem('yanmo_token');
                location.href = '/login';
                throw 0;
            }
            return r.json();
        });
    }

    /* ---------- 卷名 / 页数 ---------- */

    function loadMeta() {
        return authFetch('/api/documents').then(function (j) {
            if (!j || !j.ok) return;
            var list = j.data || [];
            var doc = null;
            for (var i = 0; i < list.length; i++) {
                if (String(list[i].id) === String(sourceId)) { doc = list[i]; break; }
            }
            if (!doc) return;
            el('doc-title').textContent = doc.title || '未命名';
            el('doc-title-bar').textContent = doc.title || '展卷';
            el('doc-progress').textContent = '全卷 ' + (doc.pageCount || 1) + ' 页';
        }).catch(function () { /* 元信息失败不影响正文 */ });
    }

    /* ---------- 正文渲染 ---------- */

    function renderText(text) {
        var host = el('doc-text');
        host.textContent = '';
        blocks = [];

        var raw = String(text || '').replace(/\r\n/g, '\n');
        var chunks = raw.split(/\n{2,}/);
        var headingIndex = 0;

        chunks.forEach(function (chunk) {
            var body = chunk.trim();
            if (!body) return;

            var isHeading = /^#{1,6}\s+/.test(body);
            var node = document.createElement(isHeading ? 'h3' : 'p');
            if (isHeading) {
                var level = body.match(/^#+/)[0].length;
                node.className = 'font-serif font-bold text-ink-dark mt-6 mb-3 '
                    + (level <= 2 ? 'text-lg' : 'text-base');
                node.id = 'toc-' + (headingIndex++);
                node.textContent = body.replace(/^#{1,6}\s+/, '');
            } else {
                node.className = 'mb-4';
                node.textContent = body;
            }
            host.appendChild(node);
            blocks.push({ el: node, text: node.textContent });
        });

        if (!blocks.length) {
            host.textContent = '（该资料暂无文本内容）';
        }
        buildToc();
    }

    /* ---------- 骨架导图 ---------- */

    function buildToc() {
        var list = el('toc-list');
        list.textContent = '';
        var headings = blocks.filter(function (b) { return b.el.tagName === 'H3'; });

        if (!headings.length) {
            var li = document.createElement('li');
            li.className = 'px-6 py-4 text-xs text-ink-pale tracking-widest';
            li.textContent = '本篇无小标题（共 ' + blocks.length + ' 段）';
            list.appendChild(li);
            return;
        }

        headings.forEach(function (item) {
            var li = document.createElement('li');
            var a = document.createElement('a');
            a.href = '#' + item.el.id;
            a.className = 'block px-6 py-2.5 text-ink-light hover:bg-seal/5 transition-colors no-underline';
            a.textContent = item.text;
            a.addEventListener('click', function (e) {
                e.preventDefault();
                item.el.scrollIntoView({ behavior: 'smooth', block: 'start' });
            });
            li.appendChild(a);
            list.appendChild(li);
        });
    }

    /* ---------- 卷内寻章 ---------- */

    function clearSearch() {
        var input = el('text-search-input');
        if (input) input.value = '';
        el('search-icon').classList.remove('hidden');
        el('clear-search-btn').classList.add('hidden');
        el('search-results-container').classList.add('hidden');
        el('search-results-content').textContent = '';
        el('toc-container').classList.remove('hidden');
        if (input) input.focus();
    }
    window.clearSearchFn = clearSearch;

    function snippet(text, keyword) {
        var lower = text.toLowerCase();
        var idx = lower.indexOf(keyword.toLowerCase());
        var start = Math.max(0, idx - 30);
        var end = Math.min(text.length, idx + keyword.length + 50);
        return {
            before: (start > 0 ? '…' : '') + text.slice(start, idx),
            match: text.slice(idx, idx + keyword.length),
            after: text.slice(idx + keyword.length, end) + (end < text.length ? '…' : '')
        };
    }

    function doSearch(keyword) {
        var content = el('search-results-content');
        content.textContent = '';
        el('toc-container').classList.add('hidden');
        el('search-results-container').classList.remove('hidden');

        var hits = blocks.filter(function (b) {
            return b.text.toLowerCase().indexOf(keyword.toLowerCase()) !== -1;
        });

        var head = document.createElement('div');
        head.className = 'px-6 py-2 border-b border-seal/20 flex justify-between items-center bg-seal/5 sticky top-0 z-10 backdrop-blur-sm';
        head.textContent = hits.length
            ? '全卷检出 ' + hits.length + ' 处笔墨'
            : '全卷未见「' + keyword + '」';
        content.appendChild(head);

        if (!hits.length) {
            var tip = document.createElement('p');
            tip.className = 'px-6 py-8 text-center text-xs text-ink-pale tracking-widest';
            tip.textContent = '换个词再试，或清空检索返回导图。';
            content.appendChild(tip);
            return;
        }

        var ul = document.createElement('ul');
        hits.slice(0, 30).forEach(function (item) {
            var s = snippet(item.text, keyword);
            var li = document.createElement('li');
            var a = document.createElement('a');
            a.href = '#';
            a.className = 'block px-6 py-4 border-b border-paper-border/50 hover:bg-paper transition-colors no-underline';

            var p = document.createElement('p');
            p.className = 'font-serif text-sm text-ink-base leading-relaxed';
            p.appendChild(document.createTextNode(s.before));
            var mark = document.createElement('mark');
            mark.className = 'bg-seal/10 text-seal px-0.5 font-bold';
            mark.textContent = s.match;
            p.appendChild(mark);
            p.appendChild(document.createTextNode(s.after));

            a.appendChild(p);
            a.addEventListener('click', function (e) {
                e.preventDefault();
                item.el.scrollIntoView({ behavior: 'smooth', block: 'center' });
                item.el.classList.add('bg-seal/5');
                setTimeout(function () { item.el.classList.remove('bg-seal/5'); }, 1600);
            });
            li.appendChild(a);
            ul.appendChild(li);
        });
        content.appendChild(ul);

        var tail = document.createElement('div');
        tail.className = 'px-6 py-8 text-center';
        tail.innerHTML = '<span class="text-[10px] font-sans text-ink-pale tracking-widest">—— 已到达卷尾 ——</span>';
        content.appendChild(tail);
    }

    function bindSearch() {
        var input = el('text-search-input');
        var clearBtn = el('clear-search-btn');
        var icon = el('search-icon');
        if (!input) return;

        input.addEventListener('keydown', function (e) {
            if (e.key === 'Enter') {
                var q = input.value.trim();
                if (q) doSearch(q);
            }
        });

        input.addEventListener('input', function () {
            var has = input.value.trim().length > 0;
            icon.classList.toggle('hidden', has);
            clearBtn.classList.toggle('hidden', !has);
            clearBtn.classList.toggle('flex', has);
            if (!has) clearSearch();
        });

        clearBtn.addEventListener('click', clearSearch);
    }

    /* ---------- 案文摘录 ---------- */

    function bindSelection() {
        var article = el('doc-text');
        var area = el('selected-text-area');
        var box = el('extraction-box');
        if (!article) return;

        article.addEventListener('mouseup', function () {
            var sel = window.getSelection ? window.getSelection() : null;
            var text = sel ? String(sel).trim() : '';
            if (!text) return;
            el('selected-text-content').textContent = text;
            area.style.display = 'block';
            box.style.display = 'none';
        });
    }

    /* ---------- 启动 ---------- */

    function init() {
        bindSearch();
        bindSelection();
        loadMeta();
        authFetch('/api/documents/' + sourceId + '/text').then(function (j) {
            if (!j || !j.ok) {
                el('doc-text').textContent = '正文加载失败';
                return;
            }
            renderText(j.data && j.data.text);
            if (j.data && j.data.pageCount) {
                el('doc-progress').textContent = '全卷 ' + j.data.pageCount + ' 页';
                el('page-indicator').textContent = '第 1 页 / 共 ' + j.data.pageCount + ' 页';
            }
        }).catch(function (e) {
            if (e !== 0) el('doc-text').textContent = '正文加载失败';
        });
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
