/*
 * 收匣 · 共享交互（书案与温顾共用）
 *
 * 提供：
 *   YanMoTrash.askConfirm(title, desc, onOk)  纸面确认层（Esc / 点击遮罩关闭）
 *   YanMoTrash.toastUndo(text, label, onUndo) 5 秒撤销条
 *   YanMoTrash.open() / close() / refresh()   废纸篓抽屉
 *
 * 页面约定：
 *   - 任意带 .trash-trigger 的按钮点击后打开抽屉；
 *   - 抽屉里「还」调用 POST /api/{documents|cards}/{id}/restore；
 *   - 恢复成功后若页面定义了 window.onTrashRestored(kind, id)，再通知页面刷新数据。
 */
(function () {
    'use strict';

    var ACOPT = window.YanMoPage ? { signal: window.YanMoPage.signal } : undefined;

    var TOKEN_KEY = 'yanmo_token';
    var RETENTION_DAYS = 30;

    function token() {
        try { return sessionStorage.getItem(TOKEN_KEY); } catch (e) { return null; }
    }

    function api(url, options) {
        options = options || {};
        options.headers = options.headers || {};
        var t = token();
        if (t) options.headers.Authorization = 'Bearer ' + t;
        return fetch(url, options).then(function (r) {
            if (r.status === 401) {
                sessionStorage.removeItem(TOKEN_KEY);
                window.location.href = '/login';
                throw new Error('unauthorized');
            }
            if (!r.ok) throw new Error(url + ' -> ' + r.status);
            return r.json().then(function (b) { return b.data === undefined ? b : b.data; });
        });
    }

    var veil = null, toast = null, toastText = null, toastBtn = null, toastTimer = null;
    var drawer = null, mask = null, body = null;
    var pending = null;

    /* ---------- 确认层 ---------- */
    function askConfirm(title, desc, onOk) {
        if (!veil) return;
        var t = document.getElementById('confirm-title');
        var d = document.getElementById('confirm-desc');
        if (t) t.textContent = title;
        if (d) d.textContent = desc;
        pending = onOk;
        veil.classList.add('on');
        var ok = document.getElementById('confirm-ok');
        if (ok) ok.focus();
    }

    function closeConfirm() {
        if (veil) veil.classList.remove('on');
        pending = null;
    }

    /* ---------- 撤销条 ---------- */
    function toastUndo(text, label, onUndo) {
        if (!toast) return;
        if (toastText) toastText.textContent = text;
        if (toastBtn) {
            toastBtn.textContent = label;
            toastBtn.style.display = label ? '' : 'none';
            toastBtn.onclick = function () {
                toast.classList.remove('on');
                clearTimeout(toastTimer);
                if (onUndo) onUndo();
            };
        }
        toast.classList.add('on');
        clearTimeout(toastTimer);
        toastTimer = setTimeout(function () { toast.classList.remove('on'); }, 5000);
    }

    /* ---------- 废纸篓 ---------- */
    function daysLeft(deletedAt) {
        var ts = Date.parse(deletedAt || '');
        if (isNaN(ts)) return RETENTION_DAYS;
        var used = Math.floor((Date.now() - ts) / 86400000);
        return Math.max(0, RETENTION_DAYS - used);
    }

    function itemHtml(kind, item) {
        var title = item.title || (kind === 'documents' ? '未命名' : '未命名卡片');
        return '<div class="item" data-kind="' + kind + '" data-id="' + item.id + '" data-title="' + escapeAttr(title) + '">'
            + '<div><b>' + escapeHtml(title) + '</b><span>剩 ' + daysLeft(item.deletedAt) + ' 天</span></div>'
            + '<button type="button" class="back">还</button>'
            + '</div>';
    }

    function renderTrash(data) {
        if (!body) return;
        var docs = (data && data.documents) || [];
        var cards = (data && data.cards) || [];
        var html = '';
        html += '<div class="grp">书籍 · ' + docs.length + '</div>';
        html += docs.length ? docs.map(function (d) { return itemHtml('documents', d); }).join('')
            : '<p style="font-size:11px;color:var(--color-ink-pale);padding:8px 0">暂无</p>';
        html += '<div class="grp">卡片 · ' + cards.length + '</div>';
        html += cards.length ? cards.map(function (c) { return itemHtml('cards', c); }).join('')
            : '<p style="font-size:11px;color:var(--color-ink-pale);padding:8px 0">暂无</p>';
        body.innerHTML = html;

        var total = docs.length + cards.length;
        Array.prototype.forEach.call(document.querySelectorAll('.trash-trigger'), function (b) {
            b.textContent = '废纸篓 · ' + total;
        });
    }

    function refresh() {
        return api('/api/trash').then(renderTrash).catch(function (err) {
            if (err && err.message === 'unauthorized') return;
            if (body) body.innerHTML = '<p style="font-size:11px;color:var(--color-seal);padding:12px 0">读取废纸篓失败</p>';
        });
    }

    function openDrawer() {
        if (!drawer) return;
        drawer.classList.add('on');
        if (mask) mask.classList.add('on');
        refresh();
    }

    function closeDrawer() {
        if (!drawer) return;
        drawer.classList.remove('on');
        if (mask) mask.classList.remove('on');
    }

    function escapeHtml(value) {
        return String(value == null ? '' : value)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }

    function escapeAttr(value) {
        return escapeHtml(value);
    }

    function init() {
        veil = document.getElementById('confirm-veil');
        toast = document.getElementById('undo-toast');
        toastText = toast && toast.querySelector('span');
        toastBtn = toast && toast.querySelector('button');
        drawer = document.getElementById('trash-drawer');
        mask = document.getElementById('trash-mask');
        body = drawer && drawer.querySelector('.body');

        if (veil) {
            var cancel = document.getElementById('confirm-cancel');
            var ok = document.getElementById('confirm-ok');
            if (cancel) cancel.addEventListener('click', closeConfirm);
            if (ok) ok.addEventListener('click', function () {
                var fn = pending;
                closeConfirm();
                if (fn) fn();
            });
            veil.addEventListener('click', function (e) {
                if (e.target === veil) closeConfirm();
            });
            document.addEventListener('keydown', function (e) {
                if (e.key === 'Escape' && veil.classList.contains('on')) closeConfirm();
            }, ACOPT);
        }

        if (mask) mask.addEventListener('click', closeDrawer);
        var closeBtn = document.getElementById('close-trash');
        if (closeBtn) closeBtn.addEventListener('click', closeDrawer);

        Array.prototype.forEach.call(document.querySelectorAll('.trash-trigger'), function (b) {
            b.addEventListener('click', function (e) {
                e.preventDefault();
                openDrawer();
            });
        });

        if (body) {
            body.addEventListener('click', function (e) {
                var btn = e.target.closest('.back');
                if (!btn) return;
                var item = btn.closest('.item');
                if (!item) return;
                var kind = item.dataset.kind;
                var id = Number(item.dataset.id);
                var title = item.dataset.title || '';
                var url = (kind === 'documents' ? '/api/documents/' : '/api/cards/') + id + '/restore';
                api(url, { method: 'POST' }).then(function () {
                    item.remove();
                    toastUndo('已还回「' + title + '」', '知道了', null);
                    refresh();
                    if (typeof window.onTrashRestored === 'function') window.onTrashRestored(kind, id);
                }).catch(function (err) {
                    if (err && err.message === 'unauthorized') return;
                    toastUndo('还回失败，请稍后重试', '', null);
                });
            });
        }

        refresh();
    }

    window.YanMoTrash = {
        askConfirm: askConfirm,
        toastUndo: toastUndo,
        open: openDrawer,
        close: closeDrawer,
        refresh: refresh
    };

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
