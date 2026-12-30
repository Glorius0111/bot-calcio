/*
 * CineFeed — patch remoto
 * ------------------------------------------------------------
 * Questo file viene scaricato dall'app ad ogni avvio.
 * Per aggiornare TUTTE le TV basta modificare questo file e
 * fare commit/push: nessun APK da reinstallare.
 *
 * URL usato dall'app:
 *   https://github.com/Glorius0111/bot-calcio/releases/latest/download/patch.js
 *
 * Pubblicazione automatica: .github/workflows/cinefeed-update.yml
 * aggiorna release e docs/cinefeed/ ad ogni push su cinefeed/patch.js.
 */
(function () {
  var VERSION = '2';
  if (window.__CF_PATCH_VER__ === VERSION) return;
  window.__CF_PATCH_VER__ = VERSION;

  try { console.log('[CineFeed] remote patch v' + VERSION); } catch (e) {}

  // Regole CSS extra, facili da aggiornare senza toccare l'app.
  var css = [
    '.socials, .tele, a[href*="t.me"] { display: none !important; }',
    '.slide-banner, .preview-dialog { display: none !important; }'
  ].join('\n');

  try {
    var s = document.getElementById('cf-remote-style');
    if (!s) {
      s = document.createElement('style');
      s.id = 'cf-remote-style';
      (document.head || document.documentElement).appendChild(s);
    }
    s.textContent = css;
  } catch (e) {}
})();
