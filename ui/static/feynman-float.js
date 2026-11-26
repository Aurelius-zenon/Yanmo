/*
 * 费曼对话浮窗化（前端优化）
 * ─────────────────────────────────────────────────────────────
 * 把 #feynman-chat-container 从资料页布局里摘出来，变成：
 *   1) 右下角可拖动的浮窗（拖标题栏移动，位置保持在视口内）
 *   2) 收起后变成一个悬浮唤起按钮，点击重新展开
 *   3) Esc 收起；窗口缩放时自动把浮窗拉回可视区
 *
 * 不改任何后端契约：容器 id、data-chat-endpoint、data-save-endpoint、
 * 以及内部的 feynman-chat-history / feynman-reply / feynman-send-btn /
 * save-card-btn 全部保持原样，reader-panel.js 与 feynman-stream.js 一行不用动。
 * 显隐仍沿用容器上的 .hidden 类（reader-panel.js 的 setMethod 就是这么切换的），
 * 这里只监听 class 变化来同步唤起按钮。
 */
(function () {
    'use strict';

    var PANEL_ID = 'feynman-chat-container';
    var STYLE_ID = 'feynman-float-style';

    var CSS = [
        '#feynman-chat-container.ff-panel {',
        '  position: fixed; right: 24px; bottom: 24px;',
        '  width: 400px; height: min(620px, 78vh); min-height: 0;',
        '  display: flex; flex-direction: column;',
        '  background: #fdfcfb; border: 1px solid #e6e2d8; border-radius: 14px;',
        '  box-shadow: 0 24px 60px -20px rgba(42,39,35,.35), 0 2px 10px rgba(42,39,35,.08);',
        '  overflow: hidden; z-index: 60; flex: 0 0 auto;',
        '  transition: box-shadow .2s ease, opacity .2s ease;',
        '}',
        '#feynman-chat-container.ff-panel.hidden { display: none; }',
        '#feynman-chat-container.ff-panel.ff-dragging { box-shadow: 0 32px 70px -18px rgba(42,39,35,.45), 0 4px 14px rgba(42,39,35,.12); }',
        '.ff-head {',
        '  display: flex; align-items: center; gap: 8px;',
        '  padding: 10px 12px; background: #fafaf7;',
        '  border-bottom: 1px solid #e6e2d8;',
        '  cursor: move; user-select: none; touch-action: none;',
        '}',
        '.ff-dot { width: 6px; height: 6px; border-radius: 999px; background: #b91c1c; flex: 0 0 auto; }',
        '.ff-title {',
        '  font-family: "Noto Serif SC", "Source Han Serif SC", "Songti SC", SimSun, serif;',
        '  font-size: 14px; font-weight: 700; letter-spacing: .08em; color: #2a2723;',
        '}',
        '.ff-sub { font-size: 10px; color: #a8a29a; margin-left: 2px; white-space: nowrap; }',
        '.ff-close {',
        '  margin-left: auto; width: 22px; height: 22px; padding: 0;',
        '  border: none; border-radius: 5px; background: transparent;',
        '  color: #6f6a62; font-size: 15px; line-height: 20px; cursor: pointer;',
        '}',
        '.ff-close:hover { background: #f0eee8; color: #2a2723; }',
        '.ff-panel #feynman-chat-history { margin: 10px 10px 8px; border-radius: 8px; flex: 1 1 auto; min-height: 0; }',
        '.ff-panel .ff-input-row { padding: 8px 10px 10px; }',
        '.ff-panel #feynman-reply { border-radius: 8px; }',
        '.ff-launcher {',
        '  position: fixed; right: 24px; bottom: 24px; z-index: 60;',
        '  display: flex; align-items: center; gap: 8px;',
        '  height: 44px; padding: 0 16px 0 6px;',
        '  border: none; border-radius: 999px; background: #b91c1c; color: #fafaf7;',
        '  box-shadow: 0 12px 30px -10px rgba(185,28,28,.55);',
        '  font-family: "Noto Serif SC", "Source Han Serif SC", "Songti SC", SimSun, serif;',
        '  font-size: 13px; letter-spacing: .1em; cursor: pointer;',
        '  opacity: 0; transform: translateY(8px); pointer-events: none;',
        '  transition: opacity .2s ease, transform .2s ease, background .2s ease;',
        '}',
        '.ff-launcher:hover { background: #991b1b; }',
        '.ff-launcher--show { opacity: 1; transform: translateY(0); pointer-events: auto; }',
        '.ff-launcher-mark {',
        '  width: 32px; height: 32px; border-radius: 999px;',
        '  display: flex; align-items: center; justify-content: center;',
        '  background: #fafaf7; color: #b91c1c; font-weight: 700;',
        '}',
        '@media (max-width: 640px) {',
        '  #feynman-chat-container.ff-panel {',
        '    left: 12px !important; right: 12px !important; bottom: 76px !important; top: auto !important;',
        '    width: auto !important; height: 62vh !important;',
        '  }',
        '  .ff-sub { display: none; }',
        '}'
    ].join('\n');

    function injectStyle() {
        if (document.getElementById(STYLE_ID)) return;
        var style = document.createElement('style');
        style.id = STYLE_ID;
        style.textContent = CSS;
        document.head.appendChild(style);
    }

    function init() {
        var panel = document.getElementById(PANEL_ID);
        if (!panel || panel.dataset.ffReady === '1') return;
        panel.dataset.ffReady = '1';

        injectStyle();

        // 脱离原布局：不再占用资料页宽度，也不再受侧栏折叠影响
        if (panel.parentNode !== document.body) {
            document.body.appendChild(panel);
        }
        panel.classList.add('ff-panel');

        // 标题栏 = 拖动把手
        var head = document.createElement('div');
        head.className = 'ff-head';
        head.innerHTML =
            '<span class="ff-dot"></span>' +
            '<span class="ff-title">费曼对话</span>' +
            '<span class="ff-sub">拖动可移动 · Esc 收起</span>' +
            '<button type="button" class="ff-close" aria-label="收起对话窗">×</button>';
        panel.insertBefore(head, panel.firstChild);

        // 唤起按钮
        var launcher = document.createElement('button');
        launcher.type = 'button';
        launcher.className = 'ff-launcher';
        launcher.setAttribute('aria-label', '打开费曼对话');
        launcher.innerHTML = '<span class="ff-launcher-mark">师</span><span>费曼对话</span>';
        document.body.appendChild(launcher);

        function isClosed() {
            return panel.classList.contains('hidden');
        }

        function syncLauncher() {
            launcher.classList.toggle('ff-launcher--show', isClosed());
        }

        function openPanel() {
            // Python 模板里「辩析」标签与聊天区联动，点开时同步一下，避免标签状态错位
            var tab = document.querySelector('.method-tab[data-method="feynman"]');
            if (tab && !tab.classList.contains('bg-paper')) tab.click();
            panel.classList.remove('hidden');
            syncLauncher();
            var history = document.getElementById('feynman-chat-history');
            if (history) history.scrollTop = history.scrollHeight;
            var reply = document.getElementById('feynman-reply');
            if (reply) reply.focus();
        }

        function closePanel() {
            panel.classList.add('hidden');
            syncLauncher();
        }

        head.querySelector('.ff-close').addEventListener('click', closePanel);
        launcher.addEventListener('click', openPanel);

        // 拖动
        var drag = null;
        head.addEventListener('pointerdown', function (e) {
            if (e.target.closest('.ff-close')) return;
            if (window.matchMedia('(max-width: 640px)').matches) return; // 小屏交给 CSS 铺满
            var rect = panel.getBoundingClientRect();
            panel.style.left = rect.left + 'px';
            panel.style.top = rect.top + 'px';
            panel.style.right = 'auto';
            panel.style.bottom = 'auto';
            drag = { dx: e.clientX - rect.left, dy: e.clientY - rect.top };
            panel.classList.add('ff-dragging');
            head.setPointerCapture(e.pointerId);
        });
        head.addEventListener('pointermove', function (e) {
            if (!drag) return;
            var w = panel.offsetWidth;
            var x = e.clientX - drag.dx;
            var y = e.clientY - drag.dy;
            // 至少留 80px 在视口内，标题栏不允许拖出顶部
            x = Math.min(Math.max(x, 80 - w), window.innerWidth - 80);
            y = Math.min(Math.max(y, 0), window.innerHeight - 48);
            panel.style.left = x + 'px';
            panel.style.top = y + 'px';
        });
        function endDrag() {
            if (!drag) return;
            drag = null;
            panel.classList.remove('ff-dragging');
        }
        head.addEventListener('pointerup', endDrag);
        head.addEventListener('pointercancel', endDrag);

        // Esc 收起
        document.addEventListener('keydown', function (e) {
            if (e.key === 'Escape' && !isClosed()) closePanel();
        });

        // 侧栏缩放时把浮窗拉回视口
        window.addEventListener('resize', function () {
            if (!panel.style.left) return;
            var w = panel.offsetWidth;
            var x = parseFloat(panel.style.left) || 0;
            var y = parseFloat(panel.style.top) || 0;
            panel.style.left = Math.min(Math.max(x, 80 - w), window.innerWidth - 80) + 'px';
            panel.style.top = Math.min(Math.max(y, 0), Math.max(window.innerHeight - 48, 0)) + 'px';
        });

        // setMethod 会直接加/删 .hidden，这里跟着同步按钮
        if (window.MutationObserver) {
            new MutationObserver(syncLauncher).observe(panel, {
                attributes: true,
                attributeFilter: ['class']
            });
        }

        syncLauncher();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
