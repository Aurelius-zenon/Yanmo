/*
 * spa-nav.js —— 站内无刷新跳转（文档不销毁，音频不中断）
 *
 * 为什么需要它？
 *   <audio> 属于文档；任何整页跳转都会先 pause 再 unloading，
 *   新文档里再 play() 又会撞上浏览器自动播放策略，于是必须「轻触续奏」。
 *   把站内跳转改成 fetch + DOM 交换后，音频引擎里的 Audio 对象始终存活，
 *   切页自然就没有断点，也不需要任何手势。
 *
 * 约定（页面脚本需要遵守）：
 *   1. 初始化不要只绑 DOMContentLoaded —— 用 window.YanMoPage.ready(fn)；
 *   2. document / window 级监听要带 { signal: window.YanMoPage.signal }，
 *      切页时统一 abort，避免旧页面的事件处理器继续作用于新 DOM；
 *   3. 定时器、rAF、临时节点用 window.YanMoPage.onLeave(fn) 回收。
 *
 * 本文件只在首次整页加载时执行一次（在 <head> 里），之后跨页常驻。
 */
(function () {
    'use strict';

    if (window.YanMoSPA) return;

    var controller = new AbortController();
    var cleanups = [];
    var inflight = false;

    window.YanMoPage = {
        get signal() { return controller.signal; },
        onLeave: function (fn) {
            if (typeof fn === 'function') cleanups.push(fn);
        },
        ready: function (fn) {
            if (document.readyState === 'loading') {
                document.addEventListener('DOMContentLoaded', fn, { once: true });
            } else {
                fn();
            }
        }
    };

    function eligibleUrl(anchor) {
        if (!anchor || !anchor.getAttribute) return null;
        var href = anchor.getAttribute('href');
        if (!href || href.charAt(0) === '#') return null;
        if (anchor.target && anchor.target !== '_self') return null;
        if (anchor.hasAttribute('download')) return null;
        if (anchor.dataset && anchor.dataset.noSpa !== undefined) return null;
        if (/^(mailto:|tel:|javascript:)/i.test(href)) return null;

        var url;
        try { url = new URL(anchor.href, location.href); } catch (e) { return null; }
        if (url.origin !== location.origin) return null;
        if (url.pathname === '/login') return null; // 登录页保持整页加载
        return url;
    }

    document.addEventListener('click', function (e) {
        if (e.defaultPrevented || e.button !== 0) return;
        if (e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
        var anchor = e.target && e.target.closest ? e.target.closest('a') : null;
        var url = eligibleUrl(anchor);
        if (!url) return;
        if (url.pathname === location.pathname && url.search === location.search) return;
        e.preventDefault();
        navigate(url.href, true);
    });

    window.addEventListener('popstate', function () {
        navigate(location.href, false);
    });

    function teardown() {
        try { controller.abort(); } catch (e) { /* 老浏览器忽略 */ }
        var list = cleanups;
        cleanups = [];
        list.forEach(function (fn) {
            try { fn(); } catch (e) { /* 单页回收失败不阻塞跳转 */ }
        });
        controller = new AbortController();
    }

    function execScript(item) {
        return new Promise(function (resolve) {
            var s = document.createElement('script');
            item.attrs.forEach(function (pair) {
                if (pair[0] === 'src' || pair[0] === 'type') return;
                s.setAttribute(pair[0], pair[1]);
            });
            if (item.src) {
                s.src = item.src;
                s.onload = function () { resolve(); };
                s.onerror = function () { resolve(); };
                document.body.appendChild(s);
            } else {
                s.textContent = item.text;
                document.body.appendChild(s);
                resolve();
            }
        });
    }

    function runScripts(list) {
        return list.reduce(function (chain, item) {
            return chain.then(function () { return execScript(item); });
        }, Promise.resolve());
    }

    function copyBody(newBody) {
        Array.prototype.slice.call(document.body.attributes).forEach(function (a) {
            document.body.removeAttribute(a.name);
        });
        Array.prototype.forEach.call(newBody.attributes, function (a) {
            document.body.setAttribute(a.name, a.value);
        });
        document.body.innerHTML = newBody.innerHTML;
    }

    function navigate(url, push) {
        if (inflight) return;
        inflight = true;

        fetch(url, {
            credentials: 'same-origin',
            headers: { 'X-Requested-With': 'yanmo-spa' }
        }).then(function (res) {
            if (!res.ok) throw new Error('http ' + res.status);
            var type = res.headers.get('content-type') || '';
            if (type.indexOf('text/html') === -1) throw new Error('not html');
            return res.text();
        }).then(function (html) {
            var doc = new DOMParser().parseFromString(html, 'text/html');
            if (!doc.body) throw new Error('no body');

            // 先把脚本摘出来：innerHTML 注入的 <script> 不会执行
            var scripts = [];
            Array.prototype.forEach.call(doc.body.querySelectorAll('script'), function (s) {
                var attrs = [];
                Array.prototype.forEach.call(s.attributes, function (a) {
                    attrs.push([a.name, a.value]);
                });
                scripts.push({ src: s.getAttribute('src'), text: s.textContent, attrs: attrs });
                s.parentNode.removeChild(s);
            });

            teardown();
            copyBody(doc.body);
            document.title = doc.title || document.title;
            if (push) history.pushState({ yanmoSpa: 1 }, '', url);
            window.scrollTo(0, 0);

            runScripts(scripts).then(function () {
                document.dispatchEvent(new CustomEvent('yanmo:page-mounted'));
                inflight = false;
            });
        }).catch(function () {
            // 任何异常（网络 / 非 HTML / 解析失败）都退回整页跳转
            location.href = url;
        });
    }

    window.YanMoSPA = { navigate: navigate };
})();
