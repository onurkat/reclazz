/* The same controls serve the home examples and standalone Hybris demo. */
(() => {
  const motion = matchMedia('(prefers-reduced-motion: reduce)');
  const tr = document.documentElement.lang === 'tr';
  const ui = JSON.parse(document.getElementById('site-strings')?.textContent || 'null');
  const label = playing => ui ? (playing ? ui.pause : ui.play) : playing ? (tr ? 'Videoyu duraklat' : 'Pause video') : (tr ? 'Videoyu oynat' : 'Play video');
  document.querySelectorAll('.film-toggle[data-for]').forEach(button => {
    const video = document.getElementById(button.dataset.for);
    if (!video) return;
    video.controls = false;
    let held = false;
    let visible = false;
    function update() {
      const playing = !video.paused;
      button.dataset.playing = String(playing);
      button.setAttribute('aria-label', label(playing));
    }
    function play() {
      video.play().catch(update);
    }
    function syncPlayback() {
      if (!visible || motion.matches || held) video.pause();
      else if (video.hasAttribute('src')) play();
    }
    if (video.dataset.src) {
      // Select the same image as the preload before assigning any poster URL.
      video.poster = matchMedia('(max-width: 600px)').matches ? video.dataset.mobilePoster : video.dataset.poster;
      // Keep the hero poster visible without fetching its film during page load.
      button.disabled = true;
      window.addEventListener('load', () => {
        video.src = video.dataset.src;
        video.preload = 'auto';
        button.disabled = false;
        syncPlayback();
      }, {once: true});
    }
    video.addEventListener('play', update);
    video.addEventListener('pause', update);
    button.addEventListener('click', () => {
      held = !video.paused;
      if (held) video.pause();
      else play();
    });
    if ('IntersectionObserver' in window) {
      const observer = new IntersectionObserver(entries => {
        visible = entries[entries.length - 1].intersectionRatio >= .5;
        syncPlayback();
      }, { threshold: .5 });
      observer.observe(video);
    }
    motion.addEventListener('change', syncPlayback);
    update();
  });

  const tabs = [...document.querySelectorAll('.hv-steps [role=tab]')];
  const image = document.getElementById('setup-img');
  if (!image || !tabs.length) return;
  const stacked = matchMedia('(max-width: 900px)');
  const orient = () => tabs[0].closest('[role=tablist]').setAttribute('aria-orientation',
    stacked.matches ? 'vertical' : 'horizontal');
  orient();
  stacked.addEventListener('change', orient);
  const select = tab => {
    tabs.forEach(t => {
      const on = t === tab;
      t.setAttribute('aria-selected', String(on));
      t.tabIndex = on ? 0 : -1;
    });
    image.src = tab.dataset.img;
    image.height = Number(tab.dataset.h);
    image.alt = tab.dataset.alt;
    image.closest('[role=tabpanel]').setAttribute('aria-labelledby', tab.id);
  };
  tabs.forEach((tab, i) => {
    tab.tabIndex = i ? -1 : 0;
    tab.addEventListener('click', () => select(tab));
    tab.addEventListener('keydown', e => {
      const key = stacked.matches ? ({ ArrowUp: 'ArrowLeft', ArrowDown: 'ArrowRight' }[e.key] || e.key) : e.key;
      const next = { ArrowRight: (i + 1) % tabs.length, ArrowLeft: (i + tabs.length - 1) % tabs.length,
        Home: 0, End: tabs.length - 1 }[key];
      if (next === undefined) return;
      e.preventDefault();
      tabs[next].focus();
      select(tabs[next]);
    });
  });
})();
