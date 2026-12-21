/* These native disclosures and their links also work without scripts. */
(() => {
  // Let the initial fragment jump finish before animating in-page navigation.
  window.addEventListener('load', () => {
    requestAnimationFrame(() => document.documentElement.classList.add('page-loaded'));
  }, {once: true});
  const menus = document.querySelectorAll('.site-menu, .language-picker');
  for (const menu of menus) {
    menu.addEventListener('toggle', () => {
      if (menu.open) for (const other of menus) if (other !== menu) other.open = false;
    });
    menu.addEventListener('click', event => {
      const link = event.target.closest('a');
      if (!link) return;
      if (link.hasAttribute('data-shared-sections')) link.hash = location.hash;
      menu.open = false;
    });
    document.addEventListener('keydown', event => {
      if (event.key === 'Escape' && menu.open) {
        menu.open = false;
        menu.querySelector('summary').focus();
      }
    });
    document.addEventListener('click', event => {
      if (menu.open && !menu.contains(event.target)) menu.open = false;
    });
  }
})();
