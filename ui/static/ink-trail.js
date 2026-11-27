// 流形墨迹追踪：鼠标移动时在 canvas 上绘制渐隐的水墨拖尾
(function() {
  var canvas, ctx, w, h;
  var trail = [];
  var rafId = null;

  function init() {
    if (window.__inkTrailCleanup) window.__inkTrailCleanup();
    canvas = document.createElement('canvas');
    canvas.className = 'ink-trail-canvas';
    document.body.appendChild(canvas);
    ctx = canvas.getContext('2d');
    resize();
    var ac = (window.YanMoPage && window.YanMoPage.signal) ? { signal: window.YanMoPage.signal } : undefined;
    window.addEventListener('resize', resize, ac);
    document.addEventListener('mousemove', onMove, ac);
    loop();
    // SPA 离开书案时停掉 rAF 并移除画布，避免旧墨迹盖在新页面上
    window.__inkTrailCleanup = function () {
      if (rafId) { cancelAnimationFrame(rafId); rafId = null; }
      if (canvas && canvas.parentNode) canvas.parentNode.removeChild(canvas);
      canvas = null;
      ctx = null;
      trail = [];
      window.__inkTrailCleanup = null;
    };
    if (window.YanMoPage) window.YanMoPage.onLeave(window.__inkTrailCleanup);
  }

  function resize() {
    w = canvas.width = window.innerWidth;
    h = canvas.height = window.innerHeight;
  }

  function onMove(e) {
    // 每次移动产生 2-3 个墨点，增加密度
    var count = 2 + Math.floor(Math.random() * 2);
    for (var j = 0; j < count; j++) {
      trail.push({
        x: e.clientX + (Math.random() - 0.5) * 6,
        y: e.clientY + (Math.random() - 0.5) * 6,
        age: 0,
        size: 3 + Math.random() * 5,
        vx: (Math.random() - 0.5) * 0.8,
        vy: (Math.random() - 0.5) * 0.8 + 0.2
      });
    }
    if (trail.length > 120) trail.splice(0, count);
  }

  function loop() {
    if (!ctx) return;
    ctx.clearRect(0, 0, w, h);

    for (var i = trail.length - 1; i >= 0; i--) {
      var p = trail[i];
      p.age++;
      p.x += p.vx;
      p.y += p.vy;
      p.vx *= 0.96;
      p.vy *= 0.96;
      p.vx += (Math.random() - 0.5) * 0.1;
      p.vy += (Math.random() - 0.5) * 0.1;

      var life = 1 - p.age / 50;
      if (life <= 0) { trail.splice(i, 1); continue; }

      var alpha = life * 0.22;
      var r = p.size * (1 + (1 - life) * 2.5);

      ctx.beginPath();
      ctx.arc(p.x, p.y, r, 0, Math.PI * 2);
      ctx.fillStyle = 'rgba(15, 15, 15, ' + alpha + ')';
      ctx.fill();
    }

    rafId = requestAnimationFrame(loop);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
