// 页面水墨转场引擎
// hx-boost 模式：链接点击由 HTMX 拦截，此处只负责初始加载淡入
(function() {
  // 初始加载淡入：等待页面资源就绪
  window.addEventListener("load", function() {
    requestAnimationFrame(function() {
      document.body.classList.add("page-ready");
    });
  });

  // 浏览器后退时也触发淡入（bfcache 恢复的页面不会重新触发 load）
  window.addEventListener("pageshow", function(e) {
    if (e.persisted) {
      document.body.classList.remove("page-ink-exit");
      document.body.classList.add("page-ready");
    }
  });
})();
