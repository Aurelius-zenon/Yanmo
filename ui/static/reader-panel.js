/*
 * reader-panel.js —— 阅读页右侧「炼化工坊」
 *
 * 两个入口（不再是三个）：
 *   静思 = 摘录原文：接住 reader-doc 派发的 yanmo:excerpt，填摘录/正面/批注，存「摘录卡」；
 *   辩析 = 与墨师对话：流式回复 + 结丹入匣（勾选轮次，背面存整段问/答）。
 *
 * 为什么不再加载 feynman-float.js：
 *   悬浮窗与右栏指向同一个对话容器，等于两个入口抢一块地方，还遮住保存按钮。
 *   现在右栏是唯一入口，折叠后由左缘/右缘按钮唤回。
 */
(function () {
    'use strict';

    var ACOPT = window.YanMoPage ? { signal: window.YanMoPage.signal } : undefined;

    var TOKEN_KEY = 'yanmo_token';

    function token() {
        try { return sessionStorage.getItem(TOKEN_KEY) || ''; } catch (e) { return ''; }
    }

    var sourceId = document.body.dataset.sourceId;

    /**
     * 当前页（1 起）。以正文渲染器为准，`data-page` 只是脚本加载前的兜底：
     * 分页后的页码只存在于 reader-doc 的内存里，静态属性不会跟着翻页变化。
     */
    function currentPageNo() {
        if (window.ReaderDoc && window.ReaderDoc.currentPage) {
            var n = Number(window.ReaderDoc.currentPage());
            if (n > 0) return n;
        }
        return Number(document.body.dataset.page || '1') || 1;
    }

    /** 同一资料同一页只对应一段会话：threadId 是「资料 + 页」的确定性映射。 */
    function threadFor(p) { return 'feynman:' + sourceId + ':' + p; }

    // 当前正在看的会话；点击旧谈或翻页时同步
    var activePage = currentPageNo();
    var activeThreadId = threadFor(activePage);
    // 已渲染到聊天区的 threadId；空串表示聊天区还没载入（或需要重载）
    var renderedThreadId = '';
    // 本卷旧谈缓存：右栏列表与「当前页有没有会话」共用同一份数据
    var oldTalks = [];

    function el(id) { return document.getElementById(id); }

    function authHeaders(extra) {
        var h = extra || {};
        h.Authorization = 'Bearer ' + token();
        return h;
    }

    function toast(text) {
        var t = el('ws-toast');
        t.textContent = text;
        t.classList.add('on');
        clearTimeout(t._timer);
        t._timer = setTimeout(function () { t.classList.remove('on'); }, 2400);
    }

    /* ---------- 分栏 ---------- */

    function switchWs(name) {
        Array.prototype.forEach.call(el('ws-tabs').querySelectorAll('button'), function (b) {
            var on = b.dataset.ws === name;
            b.classList.toggle('bg-paper-light', on);
            b.classList.toggle('text-ink-dark', on);
            b.classList.toggle('shadow-sm', on);
            b.classList.toggle('text-ink-light', !on);
        });
        el('pane-excerpt').classList.toggle('hidden', name !== 'excerpt');
        el('pane-excerpt').classList.toggle('flex', name === 'excerpt');
        el('pane-chat').classList.toggle('hidden', name !== 'chat');
        el('pane-chat').classList.toggle('flex', name === 'chat');

        // 历史轮次按需加载：只有真的切到「辩析」才去取，打开阅读页不预取
        if (name === 'chat') ensureCurrentThreadLoaded();
    }

    el('ws-tabs').addEventListener('click', function (e) {
        var btn = e.target.closest('button[data-ws]');
        if (btn) switchWs(btn.dataset.ws);
    });

    /* ---------- 静思：摘录 ---------- */

    var excerpt = null;

    document.addEventListener('yanmo:excerpt', function (e) {
        var d = e.detail || {};
        if (!d.text) return;
        excerpt = d;
        el('excerpt-text').textContent = d.text;
        el('excerpt-text').classList.remove('text-ink-pale', 'italic');

        var first = String(d.text).split(/[。！？\n]/)[0].slice(0, 60);
        el('excerpt-front').value = first;
        el('excerpt-src').textContent = '出处：《' + (d.title || '本篇') + '》第 ' + d.page + ' 页';
        switchWs('excerpt');
    }, ACOPT);

    el('save-excerpt').addEventListener('click', function () {
        if (!excerpt) {
            toast('先在正文里选中一段文字');
            return;
        }
        var front = el('excerpt-front').value.trim() || String(excerpt.text).slice(0, 60);
        var note = el('excerpt-note').value.trim();

        var back = '> ' + excerpt.text + '\n\n'
            + '出处：《' + (excerpt.title || '本篇') + '》第 ' + excerpt.page + ' 页'
            + (note ? '\n\n批注：' + note : '');

        var btn = this;
        btn.disabled = true;
        btn.textContent = '正在入匣…';

        fetch('/api/cards', {
            method: 'POST',
            headers: authHeaders({ 'Content-Type': 'application/json' }),
            body: JSON.stringify({
                front: front,
                back: back,
                chapter: '摘录',
                sourceId: Number(sourceId),
                page: excerpt.page,
                cardType: 'excerpt'
            })
        }).then(function (r) {
            return r.json().then(function (j) { return { ok: r.ok, body: j }; });
        }).then(function (res) {
            if (res.ok && res.body && res.body.ok) {
                toast('已入匣 #' + res.body.data.cardId + ' · 摘录卡');
                btn.textContent = '已入匣';
            } else {
                toast((res.body && res.body.error && res.body.error.message) || '入匣失败，请重试');
                btn.disabled = false;
                btn.textContent = '结丹入匣 · 记';
            }
        }).catch(function () {
            toast('网络异常，请重试');
            btn.disabled = false;
            btn.textContent = '结丹入匣 · 记';
        });
    });

    el('to-chat').addEventListener('click', function () {
        if (!excerpt) { toast('先选中一段原文'); return; }
        switchWs('chat');
        el('chat-input').value = '这段话怎么理解：' + excerpt.text.slice(0, 80);
        el('chat-input').focus();
    });

    /* ---------- 辩析：对话 ---------- */

    var busy = false;
    var controller = null;
    var currentTopic = 'concept';

    // 首次进入时的「论道设局」占位气泡：重置聊天区时原样还原，
    // 避免把「这一页还没聊过」渲染成一片空白。
    var introHtml = el('chat-history').innerHTML;

    function resetChatHistory() {
        el('chat-history').innerHTML = introHtml;
        renderedThreadId = '';
    }

    el('topic-switch').addEventListener('click', function (e) {
        var btn = e.target.closest('button[data-topic]');
        if (!btn) return;
        currentTopic = btn.dataset.topic;
        Array.prototype.forEach.call(this.querySelectorAll('button'), function (b) {
            var on = b === btn;
            b.classList.toggle('bg-paper-dark', on);
            b.classList.toggle('text-ink-dark', on);
            b.classList.toggle('text-ink-light', !on);
        });
    });

    function makeEl(tag, cls, text) {
        var n = document.createElement(tag);
        if (cls) n.className = cls;
        if (text != null) n.textContent = text;
        return n;
    }

    function scrollChat() {
        var h = el('chat-history');
        h.scrollTop = h.scrollHeight;
    }

    function appendUser(text) {
        var row = makeEl('div', 'flex justify-end');
        var bubble = makeEl('div', 'bg-paper border border-paper-border p-2.5 max-w-[86%] text-xs leading-6 text-ink-dark whitespace-pre-wrap');
        bubble.textContent = text;
        row.appendChild(bubble);
        el('chat-history').appendChild(row);
        scrollChat();
    }

    function appendAi() {
        var row = makeEl('div', 'flex gap-2');
        row.appendChild(makeEl('div', 'w-6 h-6 rounded bg-seal text-paper grid place-items-center font-serif text-xs flex-shrink-0', '师'));

        var box = makeEl('div', 'bg-seal/5 border border-seal/20 border-l-2 border-l-seal p-3 max-w-[86%]');
        box.appendChild(makeEl('p', 'text-[9.5px] tracking-[0.12em] text-ink-pale mb-1', '墨师 · 追问'));
        var body = makeEl('p', 'text-xs leading-6 text-ink-dark whitespace-pre-wrap');
        var status = makeEl('p', 'text-[10px] text-ink-pale mt-1');
        box.appendChild(body);
        box.appendChild(status);
        row.appendChild(box);
        el('chat-history').appendChild(row);
        scrollChat();

        return {
            setStatus: function (text) { status.textContent = text || ''; scrollChat(); },
            append: function (text) { body.textContent += text; scrollChat(); }
        };
    }

    function handleFrame(frame, ui) {        if (frame.type === 'start') ui.setStatus('正在思考…');
        else if (frame.type === 'token') ui.append(frame.text || '');
        else if (frame.type === 'tool') ui.setStatus(frame.status === 'call' ? '正在查资料…' : '资料已就绪');
        else if (frame.type === 'error') {
            ui.setStatus(frame.code === 'LLM_NOT_CONFIGURED' ? '演示模式：未配置模型' : '出错：' + (frame.message || '请稍后重试'));
        } else if (frame.type === 'done') {
            ui.setStatus(frame.elapsedMs != null ? '用时 ' + (frame.elapsedMs / 1000).toFixed(1) + 's' : '');
        }
    }

    function setBusy(next) {
        busy = next;
        el('chat-send').textContent = busy ? '停止' : '回复';
        el('chat-send').classList.toggle('bg-ink-dark', !busy);
        el('chat-send').classList.toggle('bg-seal', busy);
    }

    function send() {
        if (busy) return;
        var input = el('chat-input');
        var text = input.value.trim();
        if (!text) return;

        // 发送瞬间锁定会话：流式过程中即使翻页，本轮也不会写到别的 thread 上
        var tid = activeThreadId;
        var pno = activePage;
        renderedThreadId = tid;

        input.value = '';
        appendUser(text);
        var ui = appendAi();

        setBusy(true);
        controller = new AbortController();

        window.FeynmanStream.createChatStream({
            endpoint: '/api/feynman/chat',
            token: token(),
            signal: controller.signal,
            body: {
                message: text,
                mode: 'document',
                sourceIds: sourceId ? [Number(sourceId)] : [],
                page: pno,
                threadId: tid,
                topic: currentTopic
            },
            onFrame: function (frame) { handleFrame(frame, ui); },
            onParseError: function () { ui.setStatus('收到无法解析的数据，已忽略一帧'); }
        }).then(function () {
            setBusy(false);
            controller = null;
            // 落轮是回答结束后 2s 内的旁路动作；稍等再刷新列表，
            // 让刚聊完的这一页立刻出现在「旧谈 · 本卷」里。
            setTimeout(loadOldTalks, 1200);
        }, function (err) {
            if (err && err.name === 'AbortError') ui.setStatus('已停止生成');
            else if (err && (err.status === 401 || err.status === 403)) ui.setStatus('登录已过期，请重新登录');
            else if (err && err.code === 'LLM_NOT_CONFIGURED') ui.setStatus('演示模式：未配置模型');
            else ui.setStatus('网络异常，请重试');
            setBusy(false);
            controller = null;
        });
    }

    el('chat-send').addEventListener('click', function () {
        if (busy && controller) { controller.abort(); return; }
        send();
    });

    el('chat-input').addEventListener('keydown', function (e) {
        if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
            e.preventDefault();
            send();
        }
    });

    /* ---------- 旧谈 · 本卷（REQ-R-05/06） ---------- */

    /** 相对时间：旧谈列表只需要「多久以前」，精确到分即可。 */
    function relativeTime(iso) {
        var t = Date.parse(iso || '');
        if (isNaN(t)) return '';
        var diff = Date.now() - t;
        if (diff < 60e3) return '刚刚';
        if (diff < 3600e3) return Math.floor(diff / 60e3) + ' 分钟前';
        if (diff < 86400e3) return Math.floor(diff / 3600e3) + ' 小时前';
        if (diff < 7 * 86400e3) return Math.floor(diff / 86400e3) + ' 天前';
        var d = new Date(t);
        return (d.getMonth() + 1) + '/' + d.getDate();
    }

    /** 渲染一段历史会话：复用实时对话的 appendUser/appendAi，避免两套样式。 */
    function renderTurns(turns, pageNo) {
        var host = el('chat-history');
        host.innerHTML = '';
        host.appendChild(makeEl('p', 'text-[9.5px] tracking-[0.14em] text-ink-pale',
            '旧谈 · 第 ' + pageNo + ' 页 · 共 ' + turns.length + ' 轮'));
        turns.forEach(function (t) {
            appendUser(t.question || '');
            var ui = appendAi();
            ui.append(t.answer || '');
            ui.setStatus(t.seq ? '第 ' + t.seq + ' 轮' : '');
        });
    }

    function renderOldTalks() {
        var box = el('old-talk');
        var host = el('old-talk-list');
        if (!box || !host) return;

        // REQ-R-05 空态：整块收起，不占用法版面
        if (!oldTalks.length) {
            box.classList.add('hidden');
            box.classList.remove('flex');
            return;
        }
        box.classList.remove('hidden');
        box.classList.add('flex');
        el('old-talk-count').textContent = '（' + oldTalks.length + '）';

        // 当前页排最前：打开文档时最先看到「这一页聊过什么」
        var ordered = oldTalks.slice().sort(function (a, b) {
            var ac = a.threadId === activeThreadId ? 0 : 1;
            var bc = b.threadId === activeThreadId ? 0 : 1;
            return ac - bc;
        });

        host.innerHTML = '';
        ordered.forEach(function (s) {
            var active = s.threadId === activeThreadId;
            var row = makeEl('button', 'w-full text-left px-2.5 py-2 border-b border-paper-border hover:bg-paper-dark transition-colors'
                + (active ? ' bg-paper-dark border-l-2 border-l-seal' : ''));
            row.type = 'button';
            row.dataset.thread = s.threadId;
            row.dataset.page = String(s.page);

            var top = makeEl('div', 'flex items-center gap-1.5');
            top.appendChild(makeEl('span',
                'font-serif text-[9px] px-1 border border-paper-border text-ink-light flex-shrink-0',
                'P' + s.page));
            top.appendChild(makeEl('span', 'font-serif text-[11px] text-ink-dark truncate',
                s.title || '第 ' + s.page + ' 页的对话'));
            row.appendChild(top);

            row.appendChild(makeEl('p', 'font-sans text-[9.5px] text-ink-pale mt-0.5',
                s.turnCount + ' 轮 · ' + relativeTime(s.lastAt)));
            host.appendChild(row);
        });
    }

    /** 拉本卷旧谈列表。失败只隐藏区块（REQ-R-08），不影响阅读与新建对话。 */
    function loadOldTalks() {
        if (!sourceId) return Promise.resolve();
        return fetch('/api/feynman/sessions?sourceId=' + encodeURIComponent(sourceId) + '&limit=20',
            { headers: authHeaders() })
            .then(function (r) { return r.json(); })
            .then(function (j) {
                oldTalks = (j && j.ok && j.data) || [];
                renderOldTalks();
            })
            .catch(function () {
                oldTalks = [];
                renderOldTalks();
            });
    }

    function hasSessionFor(tid) {
        return oldTalks.some(function (s) { return s.threadId === tid; });
    }

    /** 载入某段旧谈的全部轮次（一次请求拿到摘要与轮次，避免中途切页错配）。 */
    function loadThreadHistory(tid) {
        if (!tid) return;
        renderedThreadId = tid; // 先占位，避免翻页/切页时对同一段重复请求
        fetch('/api/feynman/sessions/' + encodeURIComponent(tid), { headers: authHeaders() })
            .then(function (r) {
                return r.text().then(function (text) {
                    var body = {};
                    try { body = JSON.parse(text); } catch (e) { /* 非 JSON 按失败处理 */ }
                    if (!r.ok) throw new Error('history failed');
                    return body;
                });
            })
            .then(function (body) {
                if (renderedThreadId !== tid) return; // 用户已经切到别的页
                var data = (body && body.data) || {};
                var turns = data.turns || [];
                if (!turns.length) { resetChatHistory(); return; }
                renderTurns(turns, (data.session && data.session.page) || activePage);
            })
            .catch(function () {
                if (renderedThreadId === tid) resetChatHistory();
            });
    }

    /** 切到「辩析」时按需载入：只有当前页确有会话、且聊天区还没渲染过才请求。 */
    function ensureCurrentThreadLoaded() {
        if (busy) return;
        if (renderedThreadId === activeThreadId) return;
        if (!hasSessionFor(activeThreadId)) { resetChatHistory(); return; }
        loadThreadHistory(activeThreadId);
    }

    /**
     * 翻页同步：右栏对话跟着正文走。
     * 只在「页真的变了」或「还没渲染过该页会话」时动作，防止窗口 resize 触发的
     * 重复 renderPage 把正在看的对话清掉。
     */
    function syncPage(p) {
        if (busy) return;
        if (p === activePage && renderedThreadId === activeThreadId) return;

        activePage = p;
        activeThreadId = threadFor(p);
        renderedThreadId = '';
        renderOldTalks();

        // 聊天区不可见时不预取轮次（性能约定：按需加载）
        if (!el('pane-chat').classList.contains('hidden')) {
            resetChatHistory();
            ensureCurrentThreadLoaded();
        }
    }

    /** 点击旧谈：跨页先跳页，再载入该 thread，后续提问写入同一 threadId。 */
    function openOldTalk(tid, pageNo) {
        if (busy) { toast('正在回复，稍后再切换旧谈'); return; }
        var samePage = pageNo === currentPageNo();

        activePage = pageNo;
        activeThreadId = tid;
        renderedThreadId = '';

        if (!samePage && window.ReaderDoc && window.ReaderDoc.goToPage) {
            // renderPage 会派发 yanmo:reader-page → syncPage 统一载入
            window.ReaderDoc.goToPage(pageNo - 1);
        }
        switchWs('chat');
        renderOldTalks();
        // 同页时 syncPage 不会被触发，这里补一次载入
        if (samePage) loadThreadHistory(tid);
    }

    if (el('old-talk-toggle')) {
        el('old-talk-toggle').addEventListener('click', function () {
            var list = el('old-talk-list');
            var collapsed = list.classList.toggle('hidden');
            el('old-talk-caret').textContent = collapsed ? '▸' : '▾';
        });
    }

    if (el('old-talk-list')) {
        el('old-talk-list').addEventListener('click', function (e) {
            var btn = e.target.closest('button[data-thread]');
            if (!btn) return;
            openOldTalk(btn.dataset.thread, Number(btn.dataset.page) || 1);
        });
    }

    // 正文翻页 → 右栏切换到该页会话
    document.addEventListener('yanmo:reader-page', function (e) {
        var p = Number(e.detail && e.detail.page);
        if (p > 0) syncPage(p);
    }, ACOPT);

    loadOldTalks();

    /* ---------- 结丹入匣：轮次选择 + 预览 ---------- */

    var rounds = [];
    var pendingPreview = null;
    var saving = false;

    function selectedIndices() {
        return Array.prototype.slice.call(el('round-list').querySelectorAll('input:checked'))
            .map(function (cb) { return Number(cb.value); });
    }

    var previewTimer = null;

    function renderPreview() {
        var list = selectedIndices();
        var host = el('save-preview');
        pendingPreview = null;

        if (!list.length) {
            host.textContent = '未选择轮次';
            el('confirm-save').disabled = true;
            return;
        }

        // 先把原始问答铺出来，避免等网络时面板空着
        var picked = rounds.filter(function (r) { return list.indexOf(r.index) !== -1; });
        host.textContent = '';
        picked.forEach(function (r) {
            host.appendChild(makeEl('p', 'text-ink-dark', '问 ' + r.index + '：' + r.question));
            host.appendChild(makeEl('p', 'text-ink-light mb-1.5', '答 ' + r.index + '：' + r.answer));
        });

        // 再向后端要一次草稿：save-card 的两段式必须先 confirm=false 建草稿，才能 confirm=true 落库
        el('confirm-save').disabled = true;
        clearTimeout(previewTimer);
        previewTimer = setTimeout(function () {
            postSave(false, list).then(function (body) {
                pendingPreview = (body.data && body.data.preview) || null;
                el('confirm-save').disabled = false;
                if (!pendingPreview) return;

                host.textContent = '';
                host.appendChild(makeEl('p', 'text-seal text-[10.5px] tracking-[0.14em]', '背面预览'));
                if (pendingPreview.chapter) {
                    host.appendChild(makeEl('p', 'text-ink-light', '章节：' + pendingPreview.chapter));
                }
                if (pendingPreview.back && window.renderInkMarkdown) {
                    var box = makeEl('div', 'text-ink-base');
                    box.appendChild(window.renderInkMarkdown(pendingPreview.back));
                    host.appendChild(box);
                }
            }).catch(function (err) {
                host.appendChild(makeEl('p', 'text-seal', '预览生成失败：' + (err.message || '请重试')));
                el('confirm-save').disabled = false;
            });
        }, 260);
    }

    function postSave(confirm, roundIndices) {
        return fetch('/api/feynman/save-card', {
            method: 'POST',
            headers: authHeaders({ 'Content-Type': 'application/json' }),
            body: JSON.stringify({
                threadId: activeThreadId,
                sourceId: Number(sourceId),
                page: activePage,
                confirm: confirm,
                roundIndices: roundIndices
            })
        }).then(function (r) {
            return r.text().then(function (text) {
                var body = {};
                try { body = JSON.parse(text); } catch (e) { /* ignore */ }
                if (!r.ok) {
                    var err = new Error((body.error && body.error.message) || '保存失败');
                    err.status = r.status;
                    err.code = body.error && body.error.code;
                    throw err;
                }
                return body;
            });
        });
    }

    function openSheet() {
        if (!sourceId) { toast('需从文档页进入'); return; }
        if (saving) return;
        saving = true;

        fetch('/api/feynman/history?threadId=' + encodeURIComponent(activeThreadId), { headers: authHeaders() })
            .then(function (r) { return r.json(); })
            .then(function (j) {
                rounds = (j && j.ok && j.data && j.data.rounds) || [];
                if (!rounds.length) {
                    toast('先与墨师对答一轮，再来结丹');
                    saving = false;
                    return;
                }
                var host = el('round-list');
                host.innerHTML = '';
                rounds.forEach(function (r, i) {
                    var label = makeEl('label', 'flex gap-2 border border-paper-border bg-paper px-2.5 py-2 cursor-pointer');
                    var cb = document.createElement('input');
                    cb.type = 'checkbox';
                    cb.value = String(r.index);
                    cb.checked = i === rounds.length - 1;
                    cb.className = 'mt-0.5 accent-[#8C2220]';
                    cb.addEventListener('change', renderPreview);

                    var box = makeEl('div', 'min-w-0');
                    box.appendChild(makeEl('p', 'text-[11.5px] leading-6 text-ink-dark', '第 ' + r.index + ' 轮 · ' + r.question));
                    box.appendChild(makeEl('p', 'text-[10.5px] leading-5 text-ink-light truncate', '答：' + r.answer));

                    label.appendChild(cb);
                    label.appendChild(box);
                    host.appendChild(label);
                });
                renderPreview();
                el('save-sheet').classList.add('on');
                saving = false;
            })
            .catch(function () {
                toast('读取对话失败，请重试');
                saving = false;
            });
    }

    el('save-chat').addEventListener('click', openSheet);
    el('cancel-save').addEventListener('click', function () { el('save-sheet').classList.remove('on'); });
    el('save-sheet').addEventListener('click', function (e) {
        if (e.target === this) this.classList.remove('on');
    });

    el('confirm-save').addEventListener('click', function () {
        var list = selectedIndices();
        if (!list.length) { toast('至少选一轮再入匣'); return; }
        if (saving) return;
        saving = true;
        var btn = this;
        btn.disabled = true;
        btn.textContent = '正在入匣…';

        postSave(true, list).then(function (body) {
            var id = body.data && body.data.cardId;
            toast(id ? '已入匣 #' + id + ' · 对话卡' : '已入匣');
            el('save-sheet').classList.remove('on');
            el('save-chat').textContent = '已入匣';
        }).catch(function (err) {
            if (err.status === 409) {
                toast('确认已过期，请重试');
                el('save-sheet').classList.remove('on');
            } else {
                toast(err.status === 401 || err.status === 403 ? '请先登录' : (err.message || '入匣失败'));
            }
        }).then(function () {
            saving = false;
            btn.disabled = false;
            btn.textContent = '确认入匣';
        });
    });
})();
