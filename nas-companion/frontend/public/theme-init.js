(function () {
  try {
    var stored = localStorage.getItem('color-scheme');
    var meta = document.querySelector('meta[name="color-scheme"]');
    if (meta && (stored === 'light' || stored === 'dark')) {
      meta.setAttribute('content', stored);
    }
  } catch (e) {
    // Storage blocked; keep system preference
  }
})();
