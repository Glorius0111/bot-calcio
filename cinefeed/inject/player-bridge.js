
(function () {
  var cfVixHost = /(^|\.)vixcloud\.cc$/.test(location.hostname);
  var cfVixPath = (location.pathname || '').indexOf('/vx/') === 0;
  if (!cfVixHost && !cfVixPath) return;
  if (window.__cfPlayerBridge) return;
  window.__cfPlayerBridge = true;

  // Il sito gira dentro l'iframe del widget Tizen: window.top e' il widget,
  // mentre page.js/key-shim vivono nella pagina del sito (primo frame same-origin).
  function cfTop() {
    var w = window;
    try {
      while (w.parent && w.parent !== w) {
        var same = false;
        try { same = !!(w.parent.location && w.parent.location.hostname === location.hostname); } catch (e) { same = false; }
        if (!same) break;
        w = w.parent;
      }
    } catch (e) {}
    return w;
  }

  // L'anteprima del billboard usa zf=NN: JW Player ingrandisce il video
  // del NN% ma lo ancora a sinistra invece che al centro, così il
  // fotogramma appare spostato verso destra e tagliato. Ricentriamo
  // l'elemento video (lo scostamento giusto è metà dello zoom).
  (function () {
    var m = /[?&]zf=(\d+)/.exec(location.search);
    var zf = m ? parseInt(m[1], 10) : 0;
    if (!zf) return;
    function centerVideo() {
      var st = document.getElementById('cf-video-center');
      if (!st) {
        st = document.createElement('style');
        st.id = 'cf-video-center';
        (document.head || document.documentElement).appendChild(st);
      }
      st.textContent = '.jw-video{left:-' + (zf / 2) + '%!important;}';
    }
    try { centerVideo(); } catch (e) {}
    document.addEventListener('DOMContentLoaded', centerVideo);
  })();

  var active = false;
  var idx = 0;
  var hideTimer = null;
  var lastMin = -1;
  var lastAt = 0;

  var menuMode = false;
  var mRow = 0, mCol = 0;

  // Modalita' di ricerca: quando il fuoco e' sulla barra di avanzamento
  // Sinistra/Destra spostano la posizione del video.
  var seekMode = false;
  var seekAt = 0;
  var seekBoost = 0;
  var seekOsdTimer = null;

  function playerApi() {
    try { return window.jwplayer ? window.jwplayer('player') : null; } catch (e) { return null; }
  }

  function playerRoot() {
    try { return document.querySelector('.jwplayer'); } catch (e) { return null; }
  }

  function showBar() {
    var r = playerRoot();
    if (r) {
      r.classList.remove('jw-flag-controls-hidden');
      r.classList.remove('jw-flag-user-inactive');
      r.classList.add('cf-controls-on');
    }
    try { var p = playerApi(); if (p && p.setControls) p.setControls(true); } catch (e) {}
  }

  function hideBar() {
    closeMenu();
    var r = playerRoot();
    if (r) {
      r.classList.remove('cf-controls-on');
      r.classList.add('jw-flag-controls-hidden');
    }
  }

  function videoEl() {
    try { return document.querySelector('video'); } catch (e) { return null; }
  }

  function report(force) {
    var v = videoEl();
    if (!v || !isFinite(v.duration) || !isFinite(v.currentTime)) return;
    if (v.duration < 45) return;
    var m = Math.floor(v.currentTime / 60);
    var d = Math.round(v.duration / 60);
    if (m < 1 || d < 1) return;
    var now = Date.now();
    if (!force && m === lastMin && now - lastAt < 15000) return;
    if (!force && m !== lastMin && now - lastAt < 4000) return;
    lastMin = m;
    lastAt = now;
    try { cfTop().postMessage('WATCHTIME_UPDATE:' + m + ':' + d, '*'); } catch (e) {}
  }

  function visible(el) {
    if (!el || !el.getBoundingClientRect) return false;
    var r = el.getBoundingClientRect();
    if (r.width < 12 || r.height < 12) return false;
    var s = getComputedStyle(el);
    return s.display !== 'none' && s.visibility !== 'hidden' && Number(s.opacity) > 0.05;
  }

  function items() {
    var bar = document.querySelector('.jw-controlbar');
    if (!bar) return [];
    var all = Array.prototype.slice.call(bar.querySelectorAll('[role="button"],[role="group"]'));
    var out = [];
    for (var i = 0; i < all.length; i++) {
      var el = all[i];
      if (!visible(el)) continue;
      if (out.indexOf(el) === -1) out.push(el);
    }
    out.sort(function (a, b) {
      return a.getBoundingClientRect().left - b.getBoundingClientRect().left;
    });
    return out;
  }

  function forEach(arr, fn) { for (var i = 0; i < arr.length; i++) fn(arr[i]); }

  function settingsMenuOpen() {
    var m = document.querySelector('.jw-settings-menu');
    if (!m) return false;
    var s = getComputedStyle(m);
    if (s.display === 'none' || s.visibility === 'hidden') return false;
    var r = m.getBoundingClientRect();
    if (r.width < 20 || r.height < 20) return false;
    return m.getAttribute('aria-expanded') === 'true';
  }

  function menuTopItems() {
    var m = document.querySelector('.jw-settings-menu');
    if (!m) return [];
    var out = Array.prototype.slice.call(m.querySelectorAll('.jw-settings-topbar-buttons [role="button"]'));
    var all = Array.prototype.slice.call(m.querySelectorAll('.jw-settings-topbar [role="button"]'));
    out = out.concat(all);
    var uniq = [];
    for (var j = 0; j < out.length; j++) {
      if (uniq.indexOf(out[j]) === -1 && visible(out[j])) uniq.push(out[j]);
    }
    uniq.sort(function (a, b) {
      return a.getBoundingClientRect().left - b.getBoundingClientRect().left;
    });
    return uniq;
  }

  function menuSubItems() {
    var m = document.querySelector('.jw-settings-menu');
    if (!m) return [];
    var active = m.querySelector('.jw-settings-submenu-active');
    if (!active || !visible(active)) return [];
    var sel = '.jw-settings-content-item, [role="radio"], [role="menuitem"], ' +
      '[role="menuitemradio"], [role="menuitemcheckbox"], [role="option"], ' +
      '[role="slider"], [role="button"]';
    var all = Array.prototype.slice.call(active.querySelectorAll(sel));
    var out = [];
    for (var i = 0; i < all.length; i++) {
      if (visible(all[i]) && out.indexOf(all[i]) === -1) out.push(all[i]);
    }
    out.sort(function (a, b) {
      return a.getBoundingClientRect().top - b.getBoundingClientRect().top ||
             a.getBoundingClientRect().left - b.getBoundingClientRect().left;
    });
    return out;
  }

  function activeMenuPos(rows) {
    for (var r = 0; r < rows.length; r++) {
      for (var c = 0; c < rows[r].length; c++) {
        var el = rows[r][c];
        var cls = (el.className || '').toString();
        if (cls.indexOf('jw-settings-item-active') !== -1 ||
            el.getAttribute('aria-checked') === 'true' ||
            el.getAttribute('aria-selected') === 'true') {
          return { row: r, col: c };
        }
      }
    }
    return { row: Math.min(1, rows.length - 1), col: 0 };
  }

  function menuRows() {
    var rows = [];
    var top = menuTopItems();
    if (top.length) rows.push(top);
    var sub = menuSubItems();
    if (sub.length) {
      var groups = [];
      for (var i = 0; i < sub.length; i++) {
        var r = sub[i].getBoundingClientRect();
        var gi = -1;
        for (var g = 0; g < groups.length; g++) {
          if (Math.abs(groups[g].y - r.top) < 16) { gi = g; break; }
        }
        if (gi === -1) { groups.push({ y: r.top, items: [sub[i]] }); }
        else { groups[gi].items.push(sub[i]); }
      }
      groups.sort(function (a, b) { return a.y - b.y; });
      for (var k = 0; k < groups.length; k++) {
        groups[k].items.sort(function (a, b) {
          return a.getBoundingClientRect().left - b.getBoundingClientRect().left;
        });
        rows.push(groups[k].items);
      }
    }
    return rows;
  }

  function closeMenu() {
    var m = document.querySelector('.jw-settings-menu');
    if (m) {
      var c = m.querySelector('.jw-settings-close') || m.querySelector('[aria-label="Chiudi"]');
      if (c) { simulateClick(c); }
    }
    menuMode = false;
    mRow = 0; mCol = 0;
    var old = document.querySelectorAll('.cf-focus');
    forEach(old, function (e) { e.classList.remove('cf-focus'); });
    setTimeout(function () { paint(); }, 220);
    resetHide();
  }

  function menuPaint() {
    var old = document.querySelectorAll('.cf-focus');
    forEach(old, function (e) { e.classList.remove('cf-focus'); });
    if (!menuMode) return;
    if (!settingsMenuOpen()) { menuMode = false; paint(); return; }
    var rows = menuRows();
    if (!rows.length) { menuMode = false; paint(); return; }
    if (mRow >= rows.length) mRow = rows.length - 1;
    if (mRow < 0) mRow = 0;
    if (rows[mRow].length && mCol >= rows[mRow].length) mCol = rows[mRow].length - 1;
    if (mCol < 0) mCol = 0;
    var el = rows[mRow][mCol];
    if (el) {
      el.classList.add('cf-focus');
      try { el.focus(); } catch (e) {}
    }
  }

  function seekSlider() {
    return document.querySelector(
      '.jw-slider-time, .jw-controlbar [role="slider"][aria*="Ricerca"], ' +
      '.jw-controlbar [role="slider"][aria*="Seek"]');
  }

  function formatTime(t) {
    t = Math.max(0, Math.floor(t || 0));
    var h = Math.floor(t / 3600);
    var m = Math.floor((t % 3600) / 60);
    var s = t % 60;
    return (h ? h + ':' + (m < 10 ? '0' : '') : '') + m + ':' + (s < 10 ? '0' : '') + s;
  }

  function seekOsd(text) {
    var o = document.getElementById('cf-seek-osd');
    if (!o) {
      o = document.createElement('div');
      o.id = 'cf-seek-osd';
      (document.body || document.documentElement).appendChild(o);
    }
    o.textContent = text;
    o.classList.add('cf-on');
    if (seekOsdTimer) clearTimeout(seekOsdTimer);
    seekOsdTimer = setTimeout(function () { o.classList.remove('cf-on'); }, 1200);
  }

  // Sposta la riproduzione di delta secondi (usa l'API JW, con
  // fallback sull'elemento video). Mostra la barra e il tempo raggiunto.
  function seekBy(delta) {
    var v = videoEl();
    var p = playerApi();
    var cur = 0, dur = 0;
    try { cur = (p && p.getPosition) ? p.getPosition() : (v ? v.currentTime : 0); }
    catch (e) { cur = v ? v.currentTime : 0; }
    try { dur = (p && p.getDuration) ? p.getDuration() : (v ? v.duration : 0); }
    catch (e) { dur = v ? v.duration : 0; }
    var target = cur + delta;
    if (isFinite(dur) && dur > 0) target = Math.min(target, dur - 1);
    if (target < 0) target = 0;
    try {
      if (p && p.seek) p.seek(target);
      else if (v) v.currentTime = target;
    } catch (e) {
      try { if (v) v.currentTime = target; } catch (e2) {}
    }
    showBar();
    active = true;
    seekMode = true;
    try { cfTop().postMessage('CF_PLAYER_CONTROLS:1', '*'); } catch (e) {}
    try {
      var s = seekSlider();
      if (s) { s.classList.add('cf-focus'); s.focus(); }
    } catch (e) {}
    seekOsd((delta > 0 ? '\u23E9 +' : '\u23EA -') + Math.abs(delta) + 's   ' + formatTime(target));
    resetHide();
  }

  // Tenendo premuto il tasto il passo cresce: 10s, poi 30s, poi 60s.
  function seekKey(dir) {
    var now = Date.now();
    if (now - seekAt < 380) seekBoost++; else seekBoost = 0;
    seekAt = now;
    var step = seekBoost >= 8 ? 60 : (seekBoost >= 4 ? 30 : 10);
    seekBy((dir === 'right' ? 1 : -1) * step);
  }

  function paint() {
    if (!active) return;
    if (menuMode) { menuPaint(); return; }
    var old = document.querySelectorAll('.cf-focus');
    forEach(old, function (e) { e.classList.remove('cf-focus'); });
    if (seekMode) {
      var s = seekSlider();
      if (s) {
        s.classList.add('cf-focus');
        try { s.focus(); } catch (e) {}
      }
      return;
    }
    var list = items();
    if (list[idx]) {
      list[idx].classList.add('cf-focus');
      try { list[idx].focus(); } catch (e) {}
    }
  }

  // Passa dal cursore di avanzamento alla riga dei pulsanti.
  function focusButtons() {
    seekMode = false;
    seekBoost = 0;
    var s = seekSlider();
    if (s) { s.classList.remove('cf-focus'); try { s.blur(); } catch (e) {} }
    focusAt(idx);
  }

  function resetHide() {
    if (hideTimer) clearTimeout(hideTimer);
    hideTimer = setTimeout(hide, 12000);
  }

  function focusAt(n) {
    showBar();
    var list = items();
    if (!list.length) return;
    if (n < 0) n = 0;
    if (n >= list.length) n = list.length - 1;
    idx = n;
    try { list[idx].focus(); } catch (e) {}
    paint();
    resetHide();
  }

  function show() {
    active = true;
    seekMode = true;
    seekBoost = 0;
    seekAt = 0;
    showBar();
    try { cfTop().postMessage('CF_PLAYER_CONTROLS:1', '*'); } catch (e) {}
    idx = 0;
    var tries = 0;
    (function tick() {
      if (!active) return;
      if (seekSlider()) { paint(); resetHide(); return; }
      tries++;
      if (tries < 16) setTimeout(tick, 100);
      else { focusButtons(); resetHide(); }
    })();
  }

  function hide() {
    if (menuMode) closeMenu();
    if (!active) return;
    active = false;
    seekMode = false;
    seekBoost = 0;
    seekAt = 0;
    if (hideTimer) { clearTimeout(hideTimer); hideTimer = null; }
    var old = document.querySelectorAll('.cf-focus');
    for (var i = 0; i < old.length; i++) old[i].classList.remove('cf-focus');
    var osd = document.getElementById('cf-seek-osd');
    if (osd) osd.classList.remove('cf-on');
    if (seekOsdTimer) { clearTimeout(seekOsdTimer); seekOsdTimer = null; }
    try { if (document.activeElement && document.activeElement.blur) document.activeElement.blur(); } catch (e) {}
    hideBar();
    try { cfTop().postMessage('CF_PLAYER_CONTROLS:0', '*'); } catch (e) {}
  }

  // JW ignora i click sintetici: servono gli eventi del mouse in sequenza.
  function simulateClick(el) {
    if (!el) return;
    try {
      var r = el.getBoundingClientRect();
      var opts = {
        bubbles: true, cancelable: true, view: window, button: 0,
        clientX: r.left + r.width / 2, clientY: r.top + r.height / 2
      };
      var seq = ['pointerover', 'mouseover', 'pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click'];
      for (var i = 0; i < seq.length; i++) {
        var type = seq[i];
        var Ctor = (type.indexOf('pointer') === 0 && window.PointerEvent) ? PointerEvent : MouseEvent;
        try { el.dispatchEvent(new Ctor(type, opts)); } catch (e) {}
      }
    } catch (e) {
      try { el.click(); } catch (e2) {}
    }
  }

  function activate() {
    var list = items();
    var el = list[idx];
    if (!el) return;
    simulateClick(el);
    resetHide();
    setTimeout(function () {
      if (settingsMenuOpen()) {
        menuMode = true;
        var rr0 = menuRows();
        var p0 = activeMenuPos(rr0);
        mRow = p0.row; mCol = p0.col;
        paint();
        return;
      }
      var now = items();
      if (!now.length) { hide(); return; }
      if (idx >= now.length) idx = now.length - 1;
      if (idx < 0) idx = 0;
      try { now[idx].focus(); } catch (e) {}
      paint();
    }, 320);
  }

  // Gestione dei tasti del telecomando. Ritorna true se il tasto e' stato
  // gestito (cosi' il chiamante puo' annullare l'evento nativo).
  function handleKey(dir) {
    var down = (dir === 'down');
    var up = (dir === 'up');
    var left = (dir === 'left');
    var right = (dir === 'right');
    var enter = (dir === 'enter');

    // Menu dei server aperto: Su/Giù scelgono, OK conferma.
    if (listMode) {
      resetHide();
      if (up) {
        if (lIdx > 0) lIdx--;
        renderServers();
        return true;
      }
      if (down) {
        if (lIdx < lItems.length - 1) lIdx++;
        renderServers();
        return true;
      }
      if (enter) {
        var chosen = lItems[lIdx];
        var n = lIdx + 1;
        closeServers();
        if (chosen) simulateClick(chosen);
        seekOsd('SERVER ' + n);
        setTimeout(function () {
          try {
            var v = videoEl();
            var p2 = playerApi();
            if (p2 && p2.getState && p2.getState() !== 'playing') p2.play();
            else if (v && v.paused) v.play();
          } catch (e) {}
        }, 2500);
        setTimeout(function () { resetHide(); }, 400);
        return true;
      }
      if (left || right) return true;
      return true;
    }

    // menu impostazioni/sottotitoli: naviga i suoi elementi
    if (menuMode) {
      if (!settingsMenuOpen()) { menuMode = false; paint(); return true; }
      var rows = menuRows();
      resetHide();
      if (rows.length && !rows[mRow]) mRow = rows.length - 1;
      if (left) { if (mCol > 0) mCol--; menuPaint(); return true; }
      if (right) { if (mRow < rows.length && mCol < rows[mRow].length - 1) mCol++; menuPaint(); return true; }
      if (down) { if (mRow < rows.length - 1) { mRow++; if (mCol >= rows[mRow].length) mCol = rows[mRow].length - 1; menuPaint(); } return true; }
      if (up) { if (mRow > 0) { mRow--; if (mCol >= rows[mRow].length) mCol = rows[mRow].length - 1; menuPaint(); } else { closeMenu(); } return true; }
      if (enter) {
        var el = rows[mRow] && rows[mRow][mCol];
        if (el) {
          simulateClick(el);
          resetHide();
          setTimeout(function () {
            if (!settingsMenuOpen()) { menuMode = false; paint(); return; }
            var r2 = menuRows();
            var p2 = activeMenuPos(r2);
            mRow = p2.row; mCol = p2.col;
            menuPaint();
          }, 320);
        }
        return true;
      }
      return true;
    }

    if (!active) {
      // Controlli nascosti: Sinistra/Destra spostano subito il video,
      // Giù mostra la barra, Su apre direttamente il cambio server.
      if (left) { seekKey('left'); return true; }
      if (right) { seekKey('right'); return true; }
      if (down) { show(); return true; }
      if (up) { openServers(); return true; }
      return false;
    }

    // Cursore di avanzamento: Sinistra/Destra spostano il video (con
    // accelerazione), Giù passa ai pulsanti, Su nasconde i controlli.
    if (seekMode) {
      if (left) { seekKey('left'); return true; }
      if (right) { seekKey('right'); return true; }
      if (down) { focusButtons(); return true; }
      if (up) { hide(); return true; }
      if (enter) { focusButtons(); return true; }
      resetHide();
      return true;
    }

    // Riga dei pulsanti: Sinistra/Destra cambiano pulsante, Su torna al
    // cursore, Giù nasconde i controlli, OK attiva.
    if (down) { hide(); return true; }
    if (up) { seekMode = true; seekBoost = 0; paint(); resetHide(); return true; }
    if (left) { focusAt(idx - 1); return true; }
    if (right) { focusAt(idx + 1); return true; }
    if (enter) { activate(); return true; }
    resetHide();
    return false;
  }

  function keyDir(ev) {
    var k = ev.key || '';
    var c = ev.keyCode || 0;
    if (k === 'ArrowDown' || c === 40) return 'down';
    if (k === 'ArrowUp' || c === 38) return 'up';
    if (k === 'ArrowLeft' || c === 37) return 'left';
    if (k === 'ArrowRight' || c === 39) return 'right';
    if (k === 'Enter' || k === ' ' || c === 13 || c === 32) return 'enter';
    return '';
  }

  document.addEventListener('keydown', function (ev) {
    var dir = keyDir(ev);
    if (!dir) return;
    if (handleKey(dir)) {
      ev.preventDefault();
      ev.stopPropagation();
    }
  }, true);

  // I tasti D-pad arrivano anche dall'app nativa con postMessage: dentro il
  // player annidato il keydown nativo non sempre riesce ad arrivare.
  window.addEventListener('message', function (e) {
    if (typeof e.data !== 'string' || e.data.indexOf('CF_KEY:') !== 0) return;
    var dir = e.data.slice(7);
    if (dir === 'ok' || dir === 'center') dir = 'enter';
    if (dir === 'server') { try { openServers(); } catch (err) {} return; }
    if (dir === 'down' || dir === 'up' || dir === 'left' || dir === 'right' || dir === 'enter') {
      try { handleKey(dir); } catch (err) {}
    }
  });

  // Canale per aggiornamenti remoti del player (senza reinstallare l'APK).
  window.addEventListener('message', function (e) {
    if (typeof e.data !== 'string' || e.data.indexOf('CF_EVAL:') !== 0) return;
    try { (0, eval)(e.data.slice(8)); } catch (err) {}
  });

  // Salvataggio immediato dei progressi (chi uscita app / cambio pagina).
  window.addEventListener('message', function (e) {
    if (e && e.data === 'CF_SAVE_PROGRESS') {
      try { report(true); } catch (err) {}
    }
  });

  setInterval(function () { report(false); }, 5000);
  setInterval(function () {
    if (listMode) {
      nativeControls(true);
      showBar();
      if (hideTimer) { clearTimeout(hideTimer); hideTimer = setTimeout(hide, 12000); }
      return;
    }
    var menuOpen = settingsMenuOpen();
    if (menuOpen) {
      if (!active) {
        active = true;
        try { cfTop().postMessage('CF_PLAYER_CONTROLS:1', '*'); } catch (e) {}
      }
      showBar();
      if (hideTimer) { clearTimeout(hideTimer); hideTimer = null; }
      if (!menuMode) {
        menuMode = true;
        var rr = menuRows();
        var pp = activeMenuPos(rr);
        mRow = pp.row; mCol = pp.col;
        paint();
      }
      return;
    }
    if (!active) return;
    showBar();
    if (menuMode) {
      menuMode = false; paint();
    }
  }, 400);

  document.addEventListener('visibilitychange', function () { if (document.hidden) report(true); });
  window.addEventListener('pagehide', function () { report(true); });

  // Il pulsante nativo "puntata successiva" ha un'etichetta sbagliata.
  setInterval(function () {
    var b = document.querySelector('.next-episode');
    if (b && b.getAttribute('aria-label') !== 'Puntata successiva') {
      b.setAttribute('aria-label', 'Puntata successiva');
      b.setAttribute('title', 'Puntata successiva');
    }
  }, 1200);

  // ---- Cambio server -------------------------------------------------
  // vixcloud ha gia' la lista server nella pagina (#server-list), ma il
  // contenitore e' nascosto finche' il mouse non passa sopra il player:
  // col telecomando non e' raggiungibile. Costruiamo un menu nostro che
  // riusa le stesse voci (onclick="window.loadStream(event, N)").
  var listMode = false;
  var lItems = [];
  var lIdx = 0;

  function textOf(el) {
    try { return (el.textContent || '').replace(/\s+/g, ' ').trim(); } catch (e) { return ''; }
  }

  function nativeControls(on) {
    try { cfTop().postMessage('CF_PLAYER_CONTROLS:' + (on ? 1 : 0), '*'); } catch (e) {}
  }

  function serverNodes() {
    var out = [];
    var sel = ['#server-list .dropdown-item', '#server-list a',
      '.dropdown-menu.servers .dropdown-item', '.servers .dropdown-item'];
    for (var s = 0; s < sel.length; s++) {
      var n = document.querySelectorAll(sel[s]);
      for (var i = 0; i < n.length; i++) {
        if (out.indexOf(n[i]) === -1 && textOf(n[i])) out.push(n[i]);
      }
    }
    return out;
  }

  function srvPanel() {
    var p = document.getElementById('cf-srv-panel');
    if (!p) {
      p = document.createElement('div');
      p.id = 'cf-srv-panel';
      p.style.cssText = 'position:fixed;top:12%;right:5%;min-width:230px;max-width:40%;' +
        'padding:10px;border-radius:14px;background:rgba(10,12,16,.96);' +
        'border:1px solid rgba(255,255,255,.14);z-index:2147483001;display:none;' +
        'font:600 20px/1.25 inherit;color:#fff;box-shadow:0 16px 48px rgba(0,0,0,.65);';
      (document.body || document.documentElement).appendChild(p);
    }
    return p;
  }

  function renderServers() {
    var p = srvPanel();
    if (!listMode) { p.style.display = 'none'; return; }
    var h = '<div style="font:700 12px/1 inherit;letter-spacing:1.6px;opacity:.55;' +
      'padding:2px 8px 10px">CAMBIA SERVER</div>';
    for (var i = 0; i < lItems.length; i++) {
      var sel = (i === lIdx);
      h += '<div style="display:flex;align-items:center;gap:12px;padding:11px 14px;' +
        'border-radius:10px;' + (sel ? 'background:#2f80ed;' : '') + '">' +
        '<span style="width:14px;opacity:.9">' + (sel ? '&#9654;' : '') + '</span>' +
        '<span>' + textOf(lItems[i]) + '</span></div>';
    }
    p.innerHTML = h;
    p.style.display = 'block';
  }

  function closeServers() {
    listMode = false;
    var p = document.getElementById('cf-srv-panel');
    if (p) p.style.display = 'none';
    nativeControls(false);
  }

  function openServers() {
    var it = serverNodes();
    if (!it.length) {
      // Non ancora in pagina: prova ad aprire il dropdown vero.
      try { if (window.openDropdown) window.openDropdown(); } catch (e) {}
      var b = document.getElementById('server-btn');
      if (b) simulateClick(b);
      setTimeout(function () {
        var it2 = serverNodes();
        if (it2.length) {
          lItems = it2;
          lIdx = activeServerIndex(it2);
          listMode = true;
          showBar();
          active = true;
          nativeControls(true);
          renderServers();
          resetHide();
        } else {
          seekOsd('Server non disponibile');
        }
      }, 800);
      return;
    }
    lItems = it;
    lIdx = activeServerIndex(it);
    listMode = true;
    showBar();
    active = true;
    nativeControls(true);
    renderServers();
    resetHide();
  }

  function activeServerIndex(items) {
    for (var i = 0; i < items.length; i++) {
      var c = (items[i].className && items[i].className.toString) ? items[i].className.toString() : '';
      if (/active|selected|current/i.test(c)) return i;
    }
    return 0;
  }

  // Pulsante SERVER nella barra: raggiungibile col telecomando.
  function ensureServerBtn() {
    var bar = document.querySelector('.jw-button-container');
    if (!bar) return;
    var old = document.getElementById('cf-srv-btn');
    if (old && old.parentNode === bar) return;
    if (old && old.parentNode) old.parentNode.removeChild(old);
    var b = document.createElement('div');
    b.id = 'cf-srv-btn';
    b.setAttribute('role', 'button');
    b.setAttribute('tabindex', '0');
    b.setAttribute('aria-label', 'Cambia server');
    b.setAttribute('title', 'Cambia server');
    b.textContent = 'SERVER';
    b.style.cssText = 'display:flex;align-items:center;justify-content:center;' +
      'flex:0 0 auto;height:100%;padding:0 14px;margin:0 4px;cursor:pointer;' +
      'font:700 12px/1 inherit;letter-spacing:1.4px;color:#fff;opacity:.85;border-radius:8px;';
    b.addEventListener('click', function (ev) {
      try { ev.stopPropagation(); } catch (e) {}
      openServers();
    });
    var fs = bar.querySelector('.jw-icon-settings') || bar.querySelector('.jw-icon-fullscreen');
    if (fs && fs.parentNode === bar) bar.insertBefore(b, fs); else bar.appendChild(b);
  }
  setInterval(ensureServerBtn, 1200);

  function addStyle() {
    if (document.getElementById('cf-player-css')) return;
    var s = document.createElement('style');
    s.id = 'cf-player-css';
    s.textContent = '.jw-controlbar .cf-focus{outline:3px solid #2f80ed !important;' +
      'outline-offset:-5px !important;border-radius:10px !important;' +
      'background:rgba(47,128,237,.25) !important;}' +
      '.jw-settings-menu .cf-focus{outline:2px solid #2f80ed !important;' +
      'outline-offset:-3px !important;border-radius:6px !important;' +
      'background:rgba(47,128,237,.25) !important;}' +
      '#cf-seek-osd{position:fixed;top:50%;left:50%;transform:translate(-50%,-50%);' +
      'display:none;padding:10px 22px;border-radius:12px;z-index:2147483000;' +
      'background:rgba(8,8,10,.82);color:#fff;font-size:22px;font-weight:700;' +
      'font-family:inherit;letter-spacing:.5px;white-space:nowrap;' +
      'text-shadow:0 1px 3px rgba(0,0,0,.8);}' +
      '#cf-seek-osd.cf-on{display:block;}' +
      '.jw-controlbar .jw-slider-time.cf-focus{outline:3px solid #2f80ed !important;' +
      'outline-offset:-3px !important;border-radius:8px !important;' +
      'background:rgba(47,128,237,.22) !important;}' +
      '.jw-controlbar .jw-slider-time.cf-focus .jw-knob{' +
      'box-shadow:0 0 0 3px #2f80ed, 0 0 10px 2px rgba(47,128,237,.8) !important;}' +
      '.jwplayer.cf-controls-on .jw-controlbar{opacity:1 !important;visibility:visible !important;display:flex !important;}';;
    (document.head || document.documentElement).appendChild(s);
  }
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', addStyle, { once: true });
  } else {
    addStyle();
  }
  window.__cfPlayerBack = function () {
    try {
      if (listMode) {
        closeServers();
        try { cfTop().postMessage('CF_PLAYER_OVERLAY_CLOSED:1', '*'); } catch (e) {}
        return true;
      }
      if (menuMode && settingsMenuOpen()) { closeMenu(); try { cfTop().postMessage('CF_PLAYER_OVERLAY_CLOSED:1', '*'); } catch (e) {} return true; }
    } catch (e) {}
    try { cfTop().postMessage('CF_PLAYER_OVERLAY_CLOSED:0', '*'); } catch (e) {}
    return false;
  };
  window.addEventListener('message', function (e) {
    if (e.data !== 'CF_CLOSE_OVERLAY') return;
    try { window.__cfPlayerBack(); } catch (err) {}
  });

  // Audio dell'anteprima nel banner: il pulsante creato dall'app
  // (dopo che il sito ha rimosso la sua anteprima) comanda il player.
  window.addEventListener('message', function (e) {
    var d = e.data;
    var cmd = '';
    if (typeof d === 'string' && d.indexOf('CF_HERO_AUDIO:') === 0) cmd = d.slice(14);
    if (!cmd) return;
    try {
      var p = playerApi();
      if (!p) return;
      if (cmd === 'mute' || cmd === 'unmute') p.setMute(cmd === 'mute');
      else if (cmd === 'toggle') p.setMute(!p.getMute());
      try { cfTop().postMessage('CF_HERO_MUTED:' + (p.getMute() ? 1 : 0), '*'); } catch (err) {}
    } catch (err) {}
  });

  // Comunica lo stato reale dell'audio al pulsante del banner.
  setInterval(function () {
    try {
      var p = playerApi();
      if (!p) return;
      if (!/(^|&)zf=\d+/.test(location.search)) return;
      cfTop().postMessage('CF_HERO_MUTED:' + (p.getMute() ? 1 : 0), '*');
    } catch (err) {}
  }, 4000);
})();
