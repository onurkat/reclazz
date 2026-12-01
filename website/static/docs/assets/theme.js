/* Apply the existing site's theme preference before first paint. */
(() => {
  document.documentElement.classList.add('js');
  if (typeof HTMLDialogElement !== 'undefined' && 'showModal' in HTMLDialogElement.prototype) document.documentElement.classList.add('js-drawer');
  let theme;
  try { theme = localStorage.getItem('theme'); } catch (_) { /* Storage can be disabled. */ }
  // Light unless the visitor chose dark with the theme button.
  if (theme !== 'light' && theme !== 'dark') theme = 'light';
  document.documentElement.dataset.theme = theme;

})();
