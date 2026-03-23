// 页面水墨转场引擎
// hx-boost 模式：HTMX 拦截站内链接，beforeSwap/afterSwap 控制淡入淡出
// 非 hx-boost 链接：此处手动拦截，触发 page-ink-exit 后再跳转
(function() {
  // 淡入：等待页面资源就绪
  window.addEventListener("load", function() {
    requestAnimationFrame(function() {
      document.body.classList.add("page-ready");
    });
  });

  // 淡出：拦截非 HTMX 的站内链接跳转
  document.addEventListener("click", function(e) {
    var link = e.target.closest("a[href]");
    if (!link) return;
    var href = link.getAttribute("href");
    if (!href) return;
    // 跳过外部链接、锚点、javascript:、以及已被 hx-boost 接管的链接
    if (href.startsWith("http") || href.startsWith("#") || href.startsWith("javascript")) return;
    // 若链接带有 hx-* 属性，由 HTMX 自己处理，不拦截
    if (link.hasAttribute("hx-get") || link.hasAttribute("hx-post") || link.hasAttribute("hx-boost")) return;

    e.preventDefault();
    document.body.classList.remove("page-ready");
    document.body.classList.add("page-ink-exit");
    setTimeout(function() {
      window.location.href = href;
    }, 400);
  });

  // 浏览器后退时也触发淡入（bfcache 恢复的页面不会重新触发 load）
  window.addEventListener("pageshow", function(e) {
    if (e.persisted) {
      document.body.classList.remove("page-ink-exit");
      document.body.classList.add("page-ready");
    }
  });
})();
