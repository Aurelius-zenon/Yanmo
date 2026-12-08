/*
 * reader-doc.js —— 阅读页正文：取数、分页/滚动双模式、目录树、寻章、摘录
 *
 * 分页为什么放在前端？
 *   Java 的 /api/documents/{id}/text 只负责取文本（给 AI 检索用），
 *   Markdown 资料在后端恒为一页；真正的"纸面排版"必须按浏览器字号/纸宽算，
 *   所以这里用离屏容器逐块测量，装不下就换页。
 *
 * 两种阅读方式：
 *   page   —— 一纸一页，按纸面高度分页（默认，选择记在 localStorage）
 *   scroll —— 整卷连续滚动，不再分页
 *
 * 目录：标题按 H1–H4 组树，H1–H3 常显，H4 折叠在所属 H3 下，可逐级收展。
 */
(function () {
    'use strict';

    // SPA 切页时统一回收旧页面的 document/window 监听，避免作用于新 DOM
    var ACOPT = window.YanMoPage ? { signal: window.YanMoPage.signal } : undefined;

    var TOKEN_KEY = 'yanmo_token';
    var token = null;
    try { token = sessionStorage.getItem(TOKEN_KEY); } catch (e) { token = null; }
    if (!token) { location.href = '/login'; return; }

    var MODE_KEY = 'yanmo:reader-mode';

    var sourceId = document.body.dataset.sourceId;
    var blocks = [];          // { type, text, level, ... }
    var pages = [];           // 每页是 block 下标数组
    var toc = [];             // { idx, title, level, page }
    var tocByIdx = {};        // idx -> toc item
    var tocParent = {};       // idx -> 父标题 idx
    var currentPage = 0;
    var activeHeadingIdx = null;
    var docTitle = '';
    var mode = 'page';

    function el(id) { return document.getElementById(id); }

    function api(url) {
        return fetch(url, { headers: { 'Authorization': 'Bearer ' + token } }).then(function (r) {
            if (r.status === 401 || r.status === 403) {
                sessionStorage.removeItem(TOKEN_KEY);
                location.href = '/login';
                throw new Error('unauthorized');
            }
            return r.json();
        });
    }

    function apiSend(method, url, body) {
        var opts = { method: method, headers: { 'Authorization': 'Bearer ' + token } };
        if (body !== undefined) {
            opts.headers['Content-Type'] = 'application/json';
            opts.body = JSON.stringify(body);
        }
        return fetch(url, opts).then(function (r) {
            if (r.status === 401 || r.status === 403) {
                sessionStorage.removeItem(TOKEN_KEY);
                location.href = '/login';
                throw new Error('unauthorized');
            }
            return r.json();
        });
    }

    /* ---------- 元信息 ---------- */

    function loadMeta() {
        return api('/api/documents').then(function (j) {
            if (!j || !j.ok) return;
            var list = j.data || [];
            for (var i = 0; i < list.length; i++) {
                if (String(list[i].id) === String(sourceId)) {
                    docTitle = list[i].title || '未命名';
                    break;
                }
            }
            if (!docTitle) return;
            el('doc-title').textContent = docTitle;
            el('doc-title-bar').textContent = docTitle;
            el('paper-head').textContent = docTitle;
        }).catch(function () { /* 元信息失败不影响正文 */ });
    }

    /* ---------- 分块 ---------- */

    function buildBlocks(text) {
        if (window.parseInkBlocks) {
            blocks = window.parseInkBlocks(text);
            return;
        }
        // 兜底：没有 ink-markdown 时按空行切块
        blocks = [];
        String(text || '').replace(/\r\n/g, '\n').split(/\n{2,}/).forEach(function (chunk) {
            var body = chunk.trim();
            if (!body) return;
            var m = body.match(/^(#{1,6})\s+([\s\S]+)$/);
            if (m) {
                blocks.push({ type: 'heading', level: Math.min(m[1].length, 4), text: m[2].trim() });
                return;
            }
            blocks.push({ type: 'content', text: body });
        });
    }

    function createNode(idx) {
        var b = blocks[idx];
        var node;
        if (window.renderInkBlock) {
            node = window.renderInkBlock(b);
        } else if (b.type === 'heading') {
            node = document.createElement(b.level <= 2 ? 'h2' : 'h3');
            node.textContent = b.text;
        } else {
            node = document.createElement('div');
            var p = document.createElement('p');
            p.textContent = b.text;
            node.appendChild(p);
        }
        node.dataset.idx = String(idx);
        if (b.type === 'heading') node.id = 'sec-' + idx;
        return node;
    }

    /* ---------- 分页 ---------- */

    function paginate() {
        var measure = el('paper-measure');
        var body = el('paper-body');
        measure.style.width = body.clientWidth + 'px';
        measure.innerHTML = '';

        var pageHeight = body.clientHeight;
        pages = [[]];
        toc = [];
        tocByIdx = {};
        tocParent = {};
        var pageIdx = 0;

        blocks.forEach(function (b, idx) {
            var node = createNode(idx);
            measure.appendChild(node);

            if (measure.scrollHeight > pageHeight && measure.children.length > 1) {
                measure.removeChild(node);
                pages.push([]);
                pageIdx += 1;
                measure.innerHTML = '';
                measure.appendChild(node);
            }

            pages[pageIdx].push(idx);
            if (b.type === 'heading') {
                var item = { idx: idx, title: b.text, level: b.level, page: pageIdx };
                toc.push(item);
                tocByIdx[idx] = item;
            }
        });

        measure.innerHTML = ''; // 避免与正文里的 sec-* 出现重复 id
        el('page-total').textContent = String(pages.length);
        buildToc();
    }

    /* ---------- 目录树 ---------- */

    function buildTocLi(node) {
            var item = node.item;
            var li = document.createElement('li');
            li.className = 'toc-node';
            li.dataset.idx = String(item.idx);

            var row = document.createElement('div');
            row.className = 'toc-row';
            row.style.paddingLeft = ((item.level - 1) * 11) + 'px';

            var caret = document.createElement('button');
            caret.type = 'button';
            caret.className = 'toc-caret';
            caret.tabIndex = -1;

            var link = document.createElement('button');
            link.type = 'button';
            link.className = 'toc-link lv-' + item.level;
            link.textContent = item.title;
            link.title = item.title;
            link.dataset.idx = String(item.idx);
            link.addEventListener('click', function () { jumpToBlock(item.idx); });

            if (node.children.length) {
                caret.textContent = '›';
                caret.setAttribute('aria-label', '展开或收起');
                caret.addEventListener('click', function (e) {
                    e.stopPropagation();
                    var open = li.classList.toggle('expanded');
                    li.setAttribute('aria-expanded', open ? 'true' : 'false');
                });
                // H1–H3 常显；H4 折叠在所属 H3 下
                li.classList.toggle('expanded', item.level < 3);
                li.setAttribute('aria-expanded', item.level < 3 ? 'true' : 'false');
            } else {
                caret.classList.add('is-leaf');
            }

            row.appendChild(caret);
            row.appendChild(link);
            li.appendChild(row);

            if (node.children.length) {
                var ul = document.createElement('ul');
                ul.className = 'toc-children';
                node.children.forEach(function (child) { ul.appendChild(buildTocLi(child)); });
                li.appendChild(ul);
            }

            return li;
    }

    function buildToc() {
        var host = el('toc-list');
        host.innerHTML = '';

        if (!toc.length) {
            var empty = document.createElement('li');
            empty.className = 'px-5 py-3 text-xs text-ink-pale tracking-widest';
            empty.textContent = '本篇无小标题';
            host.appendChild(empty);
            return;
        }

        var roots = [];
        var stack = [];
        toc.forEach(function (item) {
            var node = { item: item, children: [] };
            while (stack.length && stack[stack.length - 1].item.level >= item.level) stack.pop();
            if (stack.length) {
                var parent = stack[stack.length - 1];
                parent.children.push(node);
                tocParent[item.idx] = parent.item.idx;
            } else {
                roots.push(node);
            }
            stack.push(node);
        });

        roots.forEach(function (node) { host.appendChild(buildTocLi(node)); });
        updateActiveToc();
    }

    function expandAncestors(idx) {
        var p = tocParent[idx];
        var guard = 0;
        while (p != null && guard < 20) {
            var li = el('toc-list').querySelector('.toc-node[data-idx="' + p + '"]');
            if (li && !li.classList.contains('expanded')) {
                li.classList.add('expanded');
                li.setAttribute('aria-expanded', 'true');
            }
            p = tocParent[p];
            guard += 1;
        }
    }

    function setActiveToc(idx) {
        var host = el('toc-list');
        if (!host) return;

        // 非标题块：回溯到最近的标题
        var k = idx;
        while (k >= 0 && !tocByIdx[k]) k -= 1;
        if (k < 0) return;

        var target = tocByIdx[k];
        activeHeadingIdx = target.idx;

        Array.prototype.forEach.call(host.querySelectorAll('.toc-node.active'), function (n) {
            n.classList.remove('active');
        });

        var li = host.querySelector('.toc-node[data-idx="' + target.idx + '"]');
        if (!li) return;
        expandAncestors(target.idx);
        li.classList.add('active');

        // 目录与正文解耦：只做高亮，不把目录滚动到视口。
        // 用户可能正在翻看目录别处，自动跟随会让目录「自己乱跑」。
    }

    /** 本页没有标题时，向前找最近的一个标题作为高亮。 */
    function activeHeadingForPage(page) {
        for (var p = page; p >= 0; p--) {
            var idxs = pages[p] || [];
            for (var i = 0; i < idxs.length; i++) {
                if (blocks[idxs[i]] && blocks[idxs[i]].type === 'heading') return idxs[i];
            }
        }
        return null;
    }

    function updateActiveToc() {
        if (mode === 'scroll') { onScroll(); return; }
        var idx = activeHeadingForPage(currentPage);
        if (idx != null) setActiveToc(idx);
    }

    /* ---------- 渲染 ---------- */

    function renderPage(index, animate) {
        if (index < 0) index = 0;
        if (index > pages.length - 1) index = pages.length - 1;
        currentPage = index;

        var body = el('paper-body');
        body.innerHTML = '';
        (pages[index] || []).forEach(function (idx) {
            body.appendChild(createNode(idx));
        });

        if (animate) {
            body.classList.remove('pg-turn');
            void body.offsetWidth;
            body.classList.add('pg-turn');
        }

        el('page-input').value = String(index + 1);
        el('paper-foot').textContent = '— ' + (index + 1) + ' / ' + pages.length + ' —';
        el('doc-progress').textContent = '全卷 ' + pages.length + ' 页 · 第 ' + (index + 1) + ' 页';
        el('prev-page').disabled = index === 0;
        el('next-page').disabled = index === pages.length - 1;

        updateActiveToc();
        queueProgressSave(300);

        // 通知右栏「炼化工坊」：当前页变了，旧谈与对话应切到这一页的会话。
        // 用事件而不是让右栏轮询：分页是本文档的唯一改页入口，出口只留一处。
        document.dispatchEvent(new CustomEvent('yanmo:reader-page', {
            detail: { page: index + 1 }
        }));
    }

    function renderAll() {
        var body = el('paper-body');
        body.innerHTML = '';
        blocks.forEach(function (b, idx) {
            body.appendChild(createNode(idx));
        });
        el('paper-foot').textContent = '— 全卷通读 —';
        el('doc-progress').textContent = '全卷通读 · ' + toc.length + ' 节';
        updateActiveToc();
    }

    function pageOfBlock(idx) {
        for (var p = 0; p < pages.length; p++) {
            if (pages[p].indexOf(idx) !== -1) return p;
        }
        return 0;
    }

    function jumpToBlock(idx) {
        if (mode === 'scroll') {
            var node = el('paper-body').querySelector('[data-idx="' + idx + '"]');
            if (!node) return;
            node.scrollIntoView({ behavior: 'smooth', block: 'start' });
            node.classList.add('sel-flash');
            setTimeout(function () { node.classList.remove('sel-flash'); }, 1500);
            return;
        }
        renderPage(pageOfBlock(idx), true);
        setTimeout(function () {
            var node = el('paper-body').querySelector('[data-idx="' + idx + '"]');
            if (!node) return;
            node.classList.add('sel-flash');
            node.scrollIntoView({ block: 'nearest' });
            setTimeout(function () { node.classList.remove('sel-flash'); }, 1500);
        }, 40);
    }

    /* ---------- 阅读模式 ---------- */

    function readMode() {
        try {
            return localStorage.getItem(MODE_KEY) === 'scroll' ? 'scroll' : 'page';
        } catch (e) {
            return 'page';
        }
    }

    function saveMode(m) {
        try { localStorage.setItem(MODE_KEY, m); } catch (e) { /* 隐私模式下忽略 */ }
    }

    function applyMode(next) {
        var anchorIdx = null;
        if (next === 'scroll' && mode === 'page') {
            anchorIdx = (pages[currentPage] && pages[currentPage][0] != null) ? pages[currentPage][0] : 0;
        } else if (next === 'page' && mode === 'scroll') {
            anchorIdx = activeHeadingIdx;
        }

        mode = next === 'scroll' ? 'scroll' : 'page';
        saveMode(mode);

        document.body.classList.toggle('mode-scroll', mode === 'scroll');
        var wrap = document.querySelector('.paper-wrap');
        if (wrap) wrap.classList.toggle('mode-scroll', mode === 'scroll');

        Array.prototype.forEach.call(document.querySelectorAll('#mode-switch .mode-btn'), function (b) {
            b.classList.toggle('is-on', b.dataset.mode === mode);
        });

        if (mode === 'scroll') {
            renderAll();
            if (wrap) wrap.scrollTop = 0;
            if (anchorIdx != null) {
                var node = el('paper-body').querySelector('[data-idx="' + anchorIdx + '"]');
                if (node) node.scrollIntoView({ block: 'start' });
            }
            updateActiveToc();
        } else {
            var target = anchorIdx != null ? pageOfBlock(anchorIdx) : currentPage;
            renderPage(target, false);
        }

        // 换阅读方式本身就是"当前位置"的语义变化，顺手记一笔
        queueProgressSave(300);
    }

    var scrollTick = false;
    function onScroll() {
        if (mode !== 'scroll' || scrollTick) return;
        scrollTick = true;
        requestAnimationFrame(function () {
            scrollTick = false;
            if (mode !== 'scroll') return;
            var nodes = el('paper-body').querySelectorAll('[data-idx]');
            var line = window.innerHeight * 0.32;
            var active = null;
            for (var i = 0; i < nodes.length; i++) {
                if (nodes[i].getBoundingClientRect().top > line) break;
                var idx = Number(nodes[i].dataset.idx);
                if (tocByIdx[idx]) active = idx;
            }
            if (active != null) setActiveToc(active);
            // 滚动停止 1.2s 才落库：滚动过程中每帧都写会把接口打满
            queueProgressSave(1200);
        });
    }

    function bindMode() {
        Array.prototype.forEach.call(document.querySelectorAll('#mode-switch .mode-btn'), function (b) {
            b.addEventListener('click', function () {
                if (b.dataset.mode === mode) return;
                applyMode(b.dataset.mode);
            });
        });
        var wrap = document.querySelector('.paper-wrap');
        if (wrap) wrap.addEventListener('scroll', onScroll, { passive: true });
    }

    /* ---------- 卷内寻章 ---------- */

    function plainText(b) {
        return String(b.text || '').replace(/[*`>#-]/g, '').trim();
    }

    function clearSearch() {
        el('text-search-input').value = '';
        el('search-results').classList.add('hidden');
        el('search-results').innerHTML = '';
        el('toc-container').classList.remove('hidden');
        el('clear-search-btn').classList.add('hidden');
        el('clear-search-btn').classList.remove('flex');
    }

    function doSearch(keyword) {
        var host = el('search-results');
        host.innerHTML = '';
        el('toc-container').classList.add('hidden');
        host.classList.remove('hidden');

        var lower = keyword.toLowerCase();
        var hits = [];
        blocks.forEach(function (b, idx) {
            var text = plainText(b);
            var pos = text.toLowerCase().indexOf(lower);
            if (pos !== -1) hits.push({ idx: idx, text: text, pos: pos });
        });

        var head = document.createElement('div');
        head.className = 'px-5 py-2 text-[10px] tracking-[0.16em] text-seal bg-seal/5 border-b border-seal/20 sticky top-0';
        head.textContent = hits.length ? '全卷检出 ' + hits.length + ' 处' : '全卷未见「' + keyword + '」';
        host.appendChild(head);

        hits.slice(0, 30).forEach(function (hit) {
            var row = document.createElement('button');
            row.type = 'button';
            row.className = 'block w-full text-left px-5 py-3 border-b border-paper-border/50 hover:bg-paper transition-colors';
            var start = Math.max(0, hit.pos - 24);
            var end = Math.min(hit.text.length, hit.pos + keyword.length + 46);
            var pre = document.createTextNode((start > 0 ? '…' : '') + hit.text.slice(start, hit.pos));
            var mark = document.createElement('mark');
            mark.className = 'bg-seal/10 text-seal px-0.5';
            mark.textContent = hit.text.slice(hit.pos, hit.pos + keyword.length);
            var post = document.createTextNode(hit.text.slice(hit.pos + keyword.length, end) + (end < hit.text.length ? '…' : ''));

            var line = document.createElement('span');
            line.className = 'font-serif text-[12.5px] leading-7 text-ink-base';
            line.appendChild(pre);
            line.appendChild(mark);
            line.appendChild(post);
            row.appendChild(line);

            row.addEventListener('click', function () { jumpToBlock(hit.idx); });
            host.appendChild(row);
        });

        if (!hits.length) {
            var tip = document.createElement('p');
            tip.className = 'px-5 py-8 text-center text-xs text-ink-pale tracking-widest';
            tip.textContent = '换个词再试，或清空检索返回导图。';
            host.appendChild(tip);
        }
    }

    function bindSearch() {
        var input = el('text-search-input');
        var clear = el('clear-search-btn');

        input.addEventListener('keydown', function (e) {
            if (e.key !== 'Enter') return;
            var q = input.value.trim();
            if (q) doSearch(q);
        });

        input.addEventListener('input', function () {
            var has = input.value.trim().length > 0;
            clear.classList.toggle('hidden', !has);
            clear.classList.toggle('flex', has);
            if (!has) clearSearch();
        });

        clear.addEventListener('click', clearSearch);
    }

    /* ---------- 摘录 ---------- */

    function blockIndexFromNode(node) {
        var body = el('paper-body');
        while (node && node !== body) {
            if (node.dataset && node.dataset.idx != null) return Number(node.dataset.idx);
            node = node.parentNode;
        }
        return null;
    }

    function bindSelection() {
        var body = el('paper-body');
        body.addEventListener('mouseup', function () {
            var info = selectionInfo();
            if (!info) { hidePinFab(); return; }
            var pageNo = pages.length ? pageOfBlock(info.anchorIdx) + 1 : (currentPage + 1);

            document.dispatchEvent(new CustomEvent('yanmo:excerpt', {
                detail: { text: info.text, page: pageNo, title: docTitle }
            }));
            showPinFab(info);
        });
    }

    /** 当前选区：文字、所在块下标、包围盒；无有效选区时返回 null。 */
    function selectionInfo() {
        var sel = window.getSelection ? window.getSelection() : null;
        var text = sel ? String(sel).trim() : '';
        if (!text) return null;
        var body = el('paper-body');
        var anchor = sel.anchorNode;
        if (!anchor || !body.contains(anchor)) return null;
        var idx = blockIndexFromNode(anchor.nodeType === 1 ? anchor : anchor.parentNode);
        if (idx == null) return null;
        var rect = sel.rangeCount ? sel.getRangeAt(0).getBoundingClientRect() : null;
        if (!rect) return null;
        return { text: text, quote: text, anchorIdx: idx, rect: rect };
    }

    /* ---------- 我的书签 ---------- */

    var bookmarks = [];
    var pinState = null;

    function loadBookmarks() {
        api('/api/documents/' + sourceId + '/bookmarks').then(function (j) {
            if (!j || !j.ok) return;
            bookmarks = j.data || [];
            renderBookmarks();
        }).catch(function () { /* 书签加载失败不影响正文 */ });
    }

    function renderBookmarks() {
        var host = el('bookmark-list');
        if (!host) return;
        host.innerHTML = '';
        el('bookmark-count').textContent = String(bookmarks.length);
        el('bookmark-empty').style.display = bookmarks.length ? 'none' : 'block';

        bookmarks.forEach(function (bm) {
            var li = document.createElement('li');
            li.className = 'bm-item';

            var jump = document.createElement('button');
            jump.type = 'button';
            jump.className = 'bm-jump';
            jump.title = bm.quote || bm.title;

            var seal = document.createElement('span');
            seal.className = 'bm-seal';
            seal.textContent = '钉';

            var label = document.createElement('span');
            label.className = 'bm-label';
            label.textContent = bm.title;

            var page = document.createElement('span');
            page.className = 'bm-page';
            page.textContent = 'P' + (pageOfBlock(bm.anchorIdx) + 1);

            jump.appendChild(seal);
            jump.appendChild(label);
            jump.appendChild(page);
            jump.addEventListener('click', function () { jumpToBlock(bm.anchorIdx); });

            var acts = document.createElement('span');
            acts.className = 'bm-actions';

            var ren = document.createElement('button');
            ren.type = 'button';
            ren.className = 'bm-act';
            ren.textContent = '改';
            ren.title = '改名';
            ren.addEventListener('click', function (e) {
                e.stopPropagation();
                startRename(li, bm);
            });

            var del = document.createElement('button');
            del.type = 'button';
            del.className = 'bm-act';
            del.textContent = '删';
            del.title = '删除';
            del.addEventListener('click', function (e) {
                e.stopPropagation();
                removeBookmark(bm, del);
            });

            acts.appendChild(ren);
            acts.appendChild(del);
            li.appendChild(jump);
            li.appendChild(acts);
            host.appendChild(li);
        });
    }

    function startRename(li, bm) {
        var label = li.querySelector('.bm-label');
        if (!label) return;
        var input = document.createElement('input');
        input.className = 'bm-edit-input';
        input.maxLength = 40;
        input.value = bm.title;
        label.replaceWith(input);
        input.focus();
        input.select();

        var done = false;
        function finish(save) {
            if (done) return;
            done = true;
            var v = input.value.trim();
            if (!save || !v || v === bm.title) { renderBookmarks(); return; }
            apiSend('PATCH', '/api/bookmarks/' + bm.id, { title: v }).then(function () {
                bm.title = v;
                renderBookmarks();
            }).catch(function () { renderBookmarks(); });
        }
        input.addEventListener('keydown', function (e) {
            if (e.key === 'Enter') { e.preventDefault(); finish(true); }
            else if (e.key === 'Escape') finish(false);
        });
        input.addEventListener('blur', function () { finish(true); });
    }

    /** 两段式删除：第一次点变「确认?」，两秒内再点才真删。 */
    function removeBookmark(bm, btn) {
        if (btn.dataset.armed !== '1') {
            btn.dataset.armed = '1';
            btn.textContent = '确认?';
            setTimeout(function () {
                if (!btn.isConnected) return;
                btn.dataset.armed = '0';
                btn.textContent = '删';
            }, 2000);
            return;
        }
        apiSend('DELETE', '/api/bookmarks/' + bm.id).then(function () {
            bookmarks = bookmarks.filter(function (b) { return b.id !== bm.id; });
            renderBookmarks();
        }).catch(function () { /* 删除失败保留原条目 */ });
    }

    function showPinFab(info) {
        pinState = info;
        var fab = el('pin-fab');
        var x = info.rect.right + 8;
        var y = info.rect.bottom + 6;
        if (x + 34 > window.innerWidth) x = info.rect.left - 38;
        if (x < 4) x = 4;
        if (y + 34 > window.innerHeight) y = info.rect.top - 36;
        if (y < 4) y = 4;
        fab.style.left = x + 'px';
        fab.style.top = y + 'px';
        fab.style.display = 'grid';
    }

    function hidePinFab() {
        el('pin-fab').style.display = 'none';
        pinState = null;
    }

    function openPinPop(info) {
        pinState = info;
        el('pin-fab').style.display = 'none';
        var q = String(info.quote || '').replace(/\s+/g, ' ');
        el('pin-quote').textContent = q.length > 46 ? q.slice(0, 46) + '…' : q;
        var input = el('pin-title');
        input.value = '';
        input.placeholder = q
            ? (q.length > 12 ? q.slice(0, 12) + '…' : q)
            : '给这一处取个名…';

        var pop = el('pin-pop');
        pop.classList.add('on');
        var x = Math.max(8, Math.min(info.rect.left, window.innerWidth - 250));
        var y = info.rect.bottom + 8;
        if (y + 140 > window.innerHeight) y = Math.max(8, info.rect.top - 140);
        pop.style.left = x + 'px';
        pop.style.top = y + 'px';
        input.focus();
    }

    function closePinPop() {
        el('pin-pop').classList.remove('on');
        el('pin-title').value = '';
        pinState = null;
    }

    /** 「＋」：钉住当前视口位置（翻页模式取本页首块，滚动模式取视口上方首块）。 */
    function openPinAtCurrent() {
        var idx = currentAnchor();
        var b = blocks[idx] || {};
        var quote = String(b.text || '').replace(/\s+/g, ' ').slice(0, 60);
        var rect = { left: 0, right: 0, top: 0, bottom: 0 };
        var node = el('paper-body').querySelector('[data-idx="' + idx + '"]');
        if (node) rect = node.getBoundingClientRect();
        openPinPop({ anchorIdx: idx, quote: quote, rect: rect });
    }

    function currentAnchor() {
        if (mode === 'scroll') {
            var nodes = el('paper-body').querySelectorAll('[data-idx]');
            var fallback = 0;
            for (var i = 0; i < nodes.length; i++) {
                var idx = Number(nodes[i].dataset.idx);
                fallback = idx;
                if (nodes[i].getBoundingClientRect().top >= 90) return idx;
            }
            return fallback;
        }
        var p = pages[currentPage] || [];
        return p.length ? p[0] : 0;
    }

    function createBookmark() {
        if (!pinState) return;
        var payload = {
            anchorIdx: pinState.anchorIdx,
            quote: String(pinState.quote || '').slice(0, 120),
            title: el('pin-title').value.trim()
        };
        var okBtn = el('pin-ok');
        okBtn.disabled = true;
        apiSend('POST', '/api/documents/' + sourceId + '/bookmarks', payload).then(function (j) {
            okBtn.disabled = false;
            if (!j || !j.ok) return;
            closePinPop();
            if (window.getSelection) window.getSelection().removeAllRanges();
            bookmarks.push(j.data);
            bookmarks.sort(function (a, b) { return a.anchorIdx - b.anchorIdx || a.id - b.id; });
            el('bookmark-panel').classList.remove('collapsed');
            renderBookmarks();
        }).catch(function () { okBtn.disabled = false; });
    }

    function bindBookmarks() {
        el('bookmark-add').addEventListener('click', function (e) {
            e.stopPropagation();
            openPinAtCurrent();
        });
        el('bookmark-head').addEventListener('click', function () {
            el('bookmark-panel').classList.toggle('collapsed');
        });

        var fab = el('pin-fab');
        fab.addEventListener('mousedown', function (e) { e.preventDefault(); });
        fab.addEventListener('click', function (e) {
            e.preventDefault();
            e.stopPropagation();
            if (pinState) openPinPop(pinState);
        });

        el('pin-ok').addEventListener('click', createBookmark);
        el('pin-cancel').addEventListener('click', closePinPop);
        el('pin-title').addEventListener('keydown', function (e) {
            if (e.key === 'Enter') { e.preventDefault(); createBookmark(); }
            else if (e.key === 'Escape') closePinPop();
        });

        document.addEventListener('mousedown', function (e) {
            var pop = el('pin-pop');
            var fabEl = el('pin-fab');
            if (pop.contains(e.target) || fabEl.contains(e.target)) return;
            if (pop.classList.contains('on')) closePinPop();
            if (fabEl.style.display === 'grid') hidePinFab();
        }, ACOPT);
    }

    /* ---------- 续读：阅读位置 ---------- */

    // 库接口不可用时的兜底副本（REQ-R-08）；正常路径以库里的一行为准
    var PROGRESS_KEY = 'yanmo:reader-progress:' + sourceId;
    var progressReady = false;   // 首次定位完成前，自动保存一律丢弃，避免"卷首"覆盖旧位置
    var progressTimer = null;
    var progressSent = '';       // 上次成功写入的指纹，避免同一位置反复请求
    var resumeHintTimer = null;

    /** 当前阅读位置；正文未就绪时返回 null。 */
    function collectProgress() {
        if (!blocks.length || !pages.length) return null;
        return {
            pageNumber: currentPage,
            // 翻页模式取本页首块；滚动模式取视口上方第一个块（currentAnchor 已分模式处理）
            blockAnchor: currentAnchor(),
            scrollRatio: mode === 'scroll' ? currentScrollRatio() : 0,
            mode: mode
        };
    }

    /** 卷内滚动比例：0 顶部，1 底部；内容不足一屏时为 0。 */
    function currentScrollRatio() {
        var wrap = document.querySelector('.paper-wrap');
        if (!wrap) return 0;
        var max = wrap.scrollHeight - wrap.clientHeight;
        if (max <= 0) return 0;
        return Math.min(1, Math.max(0, wrap.scrollTop / max));
    }

    /**
     * 取上次位置：优先库接口，失败或首次（404）时读 localStorage 副本。
     * 两种情况都拿不到就返回 null，由调用方从卷首开始。
     */
    function loadProgress() {
        return api('/api/documents/' + sourceId + '/progress').then(function (j) {
            if (j && j.ok && j.data) return j.data;
            return readLocalProgress();
        }).catch(function () {
            return readLocalProgress();
        });
    }

    function readLocalProgress() {
        try {
            var raw = localStorage.getItem(PROGRESS_KEY);
            if (!raw) return null;
            var p = JSON.parse(raw);
            return (p && typeof p === 'object') ? p : null;
        } catch (e) {
            return null;
        }
    }

    /**
     * 定位到上次位置，返回落点页码；无有效记录返回 -1。
     *
     * 优先级：块锚点（换窗口宽度也不会偏）→ 页码 clamp（资料重导入后的兜底）
     * → 滚动比例（仅滚动模式，锚点找不到时用）。
     */
    function restoreProgress(p) {
        if (!p) return -1;

        var anchor = Number(p.blockAnchor);
        var hasAnchor = isFinite(anchor) && anchor >= 0 && anchor < blocks.length;

        if (mode === 'scroll') {
            var wrap = document.querySelector('.paper-wrap');
            if (wrap) {
                var node = hasAnchor
                    ? el('paper-body').querySelector('[data-idx="' + anchor + '"]')
                    : null;
                if (node) {
                    // 不能用 offsetTop：它相对的是 .paper-sheet，不是滚动容器 .paper-wrap
                    var top = node.getBoundingClientRect().top
                        - wrap.getBoundingClientRect().top + wrap.scrollTop - 12;
                    wrap.scrollTop = Math.max(0, top);
                } else {
                    var ratio = Number(p.scrollRatio);
                    if (isFinite(ratio) && ratio > 0) {
                        wrap.scrollTop = (wrap.scrollHeight - wrap.clientHeight) * Math.min(1, ratio);
                    }
                }
            }
            updateActiveToc();
            return hasAnchor ? pageOfBlock(anchor) : 0;
        }

        var page = Math.floor(Number(p.pageNumber));
        var target = hasAnchor ? pageOfBlock(anchor)
            : (isFinite(page) ? Math.min(Math.max(0, page), pages.length - 1) : 0);
        renderPage(target, false);
        return target;
    }

    /**
     * 写位置：本地副本先落（保底），再写库。
     * keepalive 只在页面隐藏时使用——普通 fetch 在切标签/锁屏时会被浏览器取消。
     */
    function persistProgress(keepalive) {
        if (!progressReady) return;
        var payload = collectProgress();
        if (!payload) return;

        try { localStorage.setItem(PROGRESS_KEY, JSON.stringify(payload)); } catch (e) { /* 隐私模式忽略 */ }

        var fingerprint = payload.pageNumber + '|' + payload.blockAnchor + '|'
            + payload.scrollRatio.toFixed(4) + '|' + payload.mode;
        if (fingerprint === progressSent) return;

        var opts = {
            method: 'PUT',
            headers: { 'Authorization': 'Bearer ' + token, 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        };
        if (keepalive) opts.keepalive = true;

        fetch('/api/documents/' + sourceId + '/progress', opts).then(function (r) {
            if (r.ok) progressSent = fingerprint;
        }).catch(function () { /* 写失败只影响下次续读，不影响本次阅读 */ });
    }

    /** 防抖保存：翻页 300ms、滚动 1200ms，共用一个计时器（后一次覆盖前一次）。 */
    function queueProgressSave(delay) {
        if (!progressReady) return;
        clearTimeout(progressTimer);
        progressTimer = setTimeout(function () {
            progressTimer = null;
            persistProgress(false);
        }, delay);
    }

    function showResumeHint(pageIndex) {
        var hint = el('resume-hint');
        if (!hint) return;
        var text = el('resume-hint-text');
        if (text) {
            text.textContent = mode === 'scroll'
                ? '已续至上次读处'
                : '已续至第 ' + (pageIndex + 1) + ' 页';
        }
        hint.classList.add('on');
        clearTimeout(resumeHintTimer);
        resumeHintTimer = setTimeout(hideResumeHint, 8000);
    }

    function hideResumeHint() {
        clearTimeout(resumeHintTimer);
        var hint = el('resume-hint');
        if (hint) hint.classList.remove('on');
    }

    /** 「回到卷首」只移动视口，不改存下的进度——下一次渲染会自然覆盖。 */
    function backToStart() {
        hideResumeHint();
        if (mode === 'scroll') {
            var wrap = document.querySelector('.paper-wrap');
            if (wrap) wrap.scrollTop = 0;
            updateActiveToc();
        } else {
            renderPage(0, true);
        }
    }

    function bindProgress() {
        var reset = el('resume-hint-reset');
        if (reset) reset.addEventListener('click', backToStart);

        // 页面隐藏/切后台是最后一次可靠的保存时机（移动端尤其如此）
        document.addEventListener('visibilitychange', function () {
            if (document.visibilityState !== 'hidden') return;
            clearTimeout(progressTimer);
            progressTimer = null;
            persistProgress(true);
        }, ACOPT);
    }

    /* ---------- 分页控件 ---------- */

    function bindPager() {
        el('prev-page').addEventListener('click', function () { renderPage(currentPage - 1, true); });
        el('next-page').addEventListener('click', function () { renderPage(currentPage + 1, true); });
        el('page-input').addEventListener('change', function () {
            var v = parseInt(this.value, 10);
            if (isNaN(v)) { this.value = String(currentPage + 1); return; }
            renderPage(v - 1, true);
        });

        document.addEventListener('keydown', function (e) {
            if (mode !== 'page') return;
            var tag = e.target && e.target.tagName;
            if (tag === 'INPUT' || tag === 'TEXTAREA') return;
            if (e.key === 'ArrowLeft') renderPage(currentPage - 1, true);
            if (e.key === 'ArrowRight') renderPage(currentPage + 1, true);
        }, ACOPT);

        var resizeTimer = null;
        window.addEventListener('resize', function () {
            if (mode === 'scroll') return; // 滚动模式不分页，无需重排
            clearTimeout(resizeTimer);
            resizeTimer = setTimeout(function () {
                var firstIdx = pages[currentPage] && pages[currentPage][0];
                paginate();
                renderPage(firstIdx == null ? 0 : pageOfBlock(firstIdx), false);
                renderBookmarks();
            }, 220);
        }, ACOPT);
    }

    /* ---------- 侧栏 ---------- */

    function bindSidebar() {
        var collapsed = false;
        function toggle() {
            collapsed = !collapsed;
            el('sidebar-left').classList.toggle('collapsed', collapsed);
            var restore = el('restore-left');
            restore.style.opacity = collapsed ? '1' : '0';
            restore.style.pointerEvents = collapsed ? 'auto' : 'none';
            restore.style.transform = collapsed ? 'translateY(-50%)' : 'translateY(-50%) translateX(-100%)';
        }
        el('collapse-left').addEventListener('click', toggle);
        el('restore-left').addEventListener('click', toggle);
    }

    /* ---------- 启动 ---------- */

    window.ReaderDoc = {
        jumpToBlock: jumpToBlock,
        /** 跳到第 pageIndex 页（0 起）；供右栏旧谈跨页续谈使用。 */
        goToPage: function (pageIndex) { renderPage(pageIndex, true); },
        currentPage: function () { return currentPage + 1; },
        title: function () { return docTitle; }
    };

    loadMeta();
    bindSearch();
    bindSelection();
    bindPager();
    bindSidebar();
    bindMode();
    bindBookmarks();
    bindProgress();

    // 正文与进度并行：进度慢不阻塞展卷，先把卷首铺好，等进度回来再定位
    var progressPromise = loadProgress();

    api('/api/documents/' + sourceId + '/text').then(function (j) {
        if (!j || !j.ok) {
            el('paper-body').textContent = '正文加载失败';
            return;
        }
        buildBlocks(j.data && j.data.text);
        // 先按纸页高度分页（同时得到目录与页码映射），再套用用户选过的阅读方式
        paginate();
        renderPage(0, false);
        applyMode(readMode());
        loadBookmarks();

        return progressPromise.then(function (p) {
            var page = -1;
            // 定位失败也必须开闸，否则整个续读功能会静默失效
            try { page = restoreProgress(p); } catch (e) { page = -1; }
            progressReady = true;
            // 停在卷首时不必打扰；只有真的「跳回去了」才提示
            var moved = page > 0 || (p && (Number(p.blockAnchor) > 0 || Number(p.scrollRatio) > 0.01));
            if (page >= 0 && moved) showResumeHint(page);
        });
    }).catch(function () {
        el('paper-body').textContent = '正文加载失败';
    });
})();
