/* Home page films: pause buttons, play capability clips only while on screen, and the setup step viewer. */
(() => {
  const reduce = matchMedia('(prefers-reduced-motion: reduce)').matches;
  const tr = document.documentElement.lang === 'tr';
  const label = playing => playing ? (tr ? 'Videoyu duraklat' : 'Pause video') : (tr ? 'Videoyu oynat' : 'Play video');
  document.querySelectorAll('.film-toggle[data-for]').forEach(button => {
    const video = document.getElementById(button.dataset.for);
    if (!video) return;
    let held = reduce;
    const show = () => { const playing = !video.paused; button.dataset.playing = String(playing); button.setAttribute('aria-label', label(playing)); };
    const play = () => { const p = video.play(); if (p && p.catch) p.catch(() => {}); };
    video.addEventListener('play', show); video.addEventListener('pause', show);
    // The hero film is attached after the page has loaded, so it never delays first paint or the load event.
    if (video.dataset.src) addEventListener('load', () => { video.src = video.dataset.src; video.preload = 'auto'; if (!reduce) play(); }, { once: true });
    button.addEventListener('click', () => { if (video.paused) { held = false; play(); } else { held = true; video.pause(); } });
    if (video.id !== 'reload-film' && 'IntersectionObserver' in window) {
      new IntersectionObserver(entries => entries.forEach(e => {
        if (e.isIntersecting && !held) play(); else if (!e.isIntersecting && !video.paused) video.pause();
      }), { threshold: 0.5 }).observe(video);
    }
    show();
  });
  const tabs = [...document.querySelectorAll('.hv-steps [role=tab]')];
  const image = document.getElementById('setup-img');
  const select = tab => {
    tabs.forEach(t => { const on = t === tab; t.setAttribute('aria-selected', String(on)); t.tabIndex = on ? 0 : -1; });
    image.src = tab.dataset.img; image.height = Number(tab.dataset.h); image.alt = tab.dataset.alt;
    image.closest('[role=tabpanel]').setAttribute('aria-labelledby', tab.id);
  };
  tabs.forEach((tab, i) => {
    tab.tabIndex = i ? -1 : 0;
    new Image().src = tab.dataset.img;
    tab.addEventListener('click', () => select(tab));
    tab.addEventListener('keydown', e => {
      const step = { ArrowRight: 1, ArrowDown: 1, ArrowLeft: -1, ArrowUp: -1 }[e.key];
      if (!step) return;
      e.preventDefault();
      const next = tabs[(i + step + tabs.length) % tabs.length]; next.focus(); select(next);
    });
  });
})();
