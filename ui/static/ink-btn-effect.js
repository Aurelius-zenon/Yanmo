// 水墨按钮 hover 动效：从左到右墨染渐变滑入
(function () {
  var STYLE_ID = "ink-btn-hover-style";
  function init() {
    if (document.getElementById(STYLE_ID)) return;
    var style = document.createElement("style");
    style.id = STYLE_ID;
    style.textContent = [
      // 伪元素覆盖层：朱红渐变，初始在左侧画外
      ".ink-btn-bg-ready::after {",
      "  content: '';",
      "  position: absolute;",
      "  inset: 0;",
      "  background: linear-gradient(to right, #8C2220, #6B1E1C 60%, #3A0E0D);",
      "  transform: translateX(-100%);",
      "  transition: transform 0.8s cubic-bezier(0.19, 1, 0.22, 1);",
      "  will-change: transform;",
      "}",
      // hover 时滑入到位
      ".ink-btn:hover .ink-btn-bg-ready::after {",
      "  transform: translateX(0);",
      "}",
    ].join("\n");
    document.head.appendChild(style);
  }
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", init);
  } else { init(); }
})();
