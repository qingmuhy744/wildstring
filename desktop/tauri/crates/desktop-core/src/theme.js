// Mirror the resolved account theme, including changes on login and system appearance changes.
(() => {
  const root = document.documentElement;
  let previous;
  new MutationObserver(() => {
    const theme = root.dataset.theme;
    if (!theme || theme === previous) return;
    previous = theme;
    fetch('/__wildstring_desktop/theme', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'X-WildString-Desktop': window.__WILDSTRING_DESKTOP__,
      },
      body: JSON.stringify({ theme }),
    }).catch(() => {});
  }).observe(root, { attributes: true, attributeFilter: ['data-theme'] });
})();
