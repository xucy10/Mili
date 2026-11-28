/* ============================================================
   Mili 文档站 · 交互脚本
   1) 滚动渐显：IntersectionObserver 触发 .reveal → .is-visible
   2) 顶部滚动进度条
   3) 导航栏滚动态
   ============================================================ */
(function () {
  'use strict';

  var prefersReducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  var revealEls = Array.prototype.slice.call(document.querySelectorAll('.reveal'));

  /* ---------- 1. 滚动渐显 ---------- */
  function showAll() {
    revealEls.forEach(function (el) { el.classList.add('is-visible'); });
  }

  if (prefersReducedMotion || !('IntersectionObserver' in window)) {
    // 无 observer 或用户偏好减弱动态：直接全部显示，保证内容可读
    showAll();
  } else {
    var observer = new IntersectionObserver(function (entries) {
      entries.forEach(function (entry) {
        if (!entry.isIntersecting) return;
        var el = entry.target;
        // data-delay → CSS transition-delay，实现同组元素阶梯式浮现
        var delay = el.getAttribute('data-delay');
        if (delay) el.style.setProperty('--d', delay);
        el.classList.add('is-visible');
        observer.unobserve(el); // 只播一次
      });
    }, {
      threshold: 0.12,
      rootMargin: '0px 0px -6% 0px'
    });

    revealEls.forEach(function (el) { observer.observe(el); });
  }

  /* ---------- 2. 滚动进度条 & 3. 导航态 ---------- */
  var progress = document.getElementById('scrollProgress');
  var nav = document.getElementById('siteNav');
  var ticking = false;

  function onScroll() {
    if (ticking) return;
    ticking = true;
    window.requestAnimationFrame(function () {
      var scrollTop = window.pageYOffset || document.documentElement.scrollTop;
      var docHeight = document.documentElement.scrollHeight - window.innerHeight;
      var ratio = docHeight > 0 ? Math.min(1, Math.max(0, scrollTop / docHeight)) : 0;

      if (progress) progress.style.transform = 'scaleX(' + ratio + ')';
      if (nav) nav.classList.toggle('nav-scrolled', scrollTop > 8);

      ticking = false;
    });
  }

  window.addEventListener('scroll', onScroll, { passive: true });
  window.addEventListener('resize', onScroll, { passive: true });
  onScroll();

  /* ---------- 移动端：点导航链接后收起（预留） ---------- */
})();
