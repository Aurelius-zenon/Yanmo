// 页面水墨转场引擎
// 核心策略：body 初始 opacity:0（CSS），等所有资源就绪后淡入，遮掩加载闪烁
(function() {
  // 淡入：等待页面资源（图片、字体、mask base64）全部就绪
  window.addEventListener("load", function() {
    // 给一帧的时间让浏览器完成布局和 mask 渲染
    requestAnimationFrame(function() {
      document.body.classList.add("page-ready");
    });
  });

  // 淡出：拦截站内链接跳转
  document.addEventListener("click", function(e) {
    var link = e.target.closest("a[href]");
    if (!link) return;
    var href = link.getAttribute("href");
    if (!href) return;
    // 跳过外部链接、锚点、javascript:、#
    if (href.startsWith("http") || href.startsWith("#") || href.startsWith("javascript")) return;

    e.preventDefault();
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
