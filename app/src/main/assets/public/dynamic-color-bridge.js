(function () {

  function apply(palette) {
    if (!palette) return;

    var L = function (h) { var n = parseInt(h.slice(1), 16);
      return .2126*(n>>16&255) + .7152*(n>>8&255) + .0722*(n&255); };
    if ((L(palette.surface) < 128) ===
        (L(palette.tertiaryContainer) > L(palette.onTertiaryContainer))) {
      var t = palette.tertiaryContainer;
      palette.tertiaryContainer = palette.onTertiaryContainer;
      palette.onTertiaryContainer = t;
    }

    window.__dynamicColors = palette;

    Object.entries(palette).forEach(function (entry) {
      document.documentElement.style.setProperty(
        '--md-' + entry[0],
        entry[1]
      );
    });

    document.documentElement.classList.add(
      'dynamic-colors-ready'
    );

    document.dispatchEvent(
      new CustomEvent('dynamic-colors-ready', {
        detail: palette
      })
    );
  }


  function loadDynamicColors() {

    if (
      window.DynamicColorBridge &&
      typeof window.DynamicColorBridge.getPalette === 'function'
    ) {

      try {

        var json =
          window.DynamicColorBridge.getPalette();

        if (json) {
          apply(JSON.parse(json));
          return true;
        }

      } catch (error) {

        console.error(
          'Dynamic color bridge failed:',
          error
        );
      }
    }

    return false;
  }


  // Try immediately.
  if (!loadDynamicColors()) {

    // Defensive retry during WebView initialization.
    var attempts = 0;

    var timer = setInterval(function () {

      attempts++;

      if (
        loadDynamicColors() ||
        attempts >= 100
      ) {
        clearInterval(timer);
      }

    }, 20);
  }

})();
