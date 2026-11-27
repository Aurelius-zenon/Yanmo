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
    var page = Number(document.body.dataset.page || '1');
    var threadId = 'feynman:' + sourceId + ':' + page;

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

    function handleFrame(frame, ui) {
        if (frame.type === 'start') ui.setStatus('正在思考…');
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
                page: page,
                threadId: threadId,
                topic: currentTopic
            },
            onFrame: function (frame) { handleFrame(frame, ui); },
            onParseError: function () { ui.setStatus('收到无法解析的数据，已忽略一帧'); }
        }).then(function () {
            setBusy(false);
            controller = null;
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
                threadId: threadId,
                sourceId: Number(sourceId),
                page: page,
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

        fetch('/api/feynman/history?threadId=' + encodeURIComponent(threadId), { headers: authHeaders() })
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
