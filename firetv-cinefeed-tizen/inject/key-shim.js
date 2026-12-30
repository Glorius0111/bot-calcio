(function(){
  if (window.__cfKeyShim) return;
  window.__cfKeyShim = true;
  var ORIG_HOST = location.hostname;
  window.__cfDbg = function(m){ try { (new Image()).src = '/__log?m=' + encodeURIComponent(m) + '&t=' + Date.now(); } catch(e) {} };
  try { window.__cfDbg('ENV tizen=' + (typeof tizen) + ' top=' + (window === window.top) + ' ua=' + (navigator.userAgent || '').slice(0,40)); } catch(e) {}

  function isPlayerPage(){
    var p = location.pathname || '';
    return p.indexOf('/watch') !== -1 || p.indexOf('/watching') !== -1 ||
           p.indexOf('/iframe/') !== -1 || p.indexOf('/vx/embed') !== -1;
  }
  function siteTopWin(){
    var w = window;
    try {
      while (w.parent && w.parent !== w) {
        var same = false;
        try { same = !!(w.parent.location && w.parent.location.hostname === location.hostname); } catch(e) { same = false; }
        if (!same) break;
        w = w.parent;
      }
    } catch(e) {}
    return w;
  }
  function isSiteTop(){
    try { return siteTopWin() === window; } catch(e) { return true; }
  }
  function relayMsg(msg){
    var sent = 0;
    function walk(doc){
      try {
        var fs = doc.querySelectorAll('iframe');
        for (var i = 0; i < fs.length; i++) {
          var w = null;
          try { w = fs[i].contentWindow; } catch(e) {}
          if (w) { try { w.postMessage(msg, '*'); sent++; } catch(e) {} }
          try { if (fs[i].contentDocument) walk(fs[i].contentDocument); } catch(e) {}
        }
      } catch(e) {}
    }
    walk(document);
    return sent;
  }
  function relayDir(dir){
    return relayMsg('CF_KEY:' + dir);
  }
  function playerDir(k){
    if (k === 'ArrowLeft' || k === 'Left') return 'left';
    if (k === 'ArrowRight' || k === 'Right') return 'right';
    if (k === 'ArrowUp' || k === 'Up') return 'up';
    if (k === 'ArrowDown' || k === 'Down') return 'down';
    return '';
  }
  function isEnterKey(k){
    return k === 'Enter' || k === 'OK' || k === 'Select' || k === 'Return';
  }
  function isMediaKey(k){
    return k === 'Play' || k === 'Pause' || k === 'PlayPause' ||
           k === 'MediaPlayPause' || k === 'MediaPlay' || k === 'MediaPause';
  }
  function isMenuKey(k){
    return k === 'Menu' || k === 'ContextMenu' || k === 'MenuKey' || k === 'XF86MenuKB';
  }
  var playerControlsActive = false;
  window.addEventListener('message', function(e){
    var d = e && e.data;
    if (d === 'CF_PLAYER_CONTROLS:1') playerControlsActive = true;
    else if (d === 'CF_PLAYER_CONTROLS:0') playerControlsActive = false;
  });
  function togglePlayback(){
    var done = false;
    function walk(w){
      if (done) return;
      try {
        var doc = w.document;
        if (w.jwplayer) {
          try {
            var p = w.jwplayer('player');
            var st = p && p.getState ? p.getState() : '';
            if (p && st && st !== 'idle') {
              if (st === 'playing') p.pause(); else p.play();
              done = true; return;
            }
          } catch(e) {}
        }
        var v = doc && doc.querySelector('video');
        if (v && (v.currentSrc || v.src || v.readyState > 0)) {
          if (v.paused) { var pr = v.play(); if (pr && pr.catch) pr.catch(function(){}); }
          else v.pause();
          done = true; return;
        }
        var fs = doc.querySelectorAll('iframe');
        for (var i = 0; i < fs.length; i++) {
          if (fs[i].contentWindow) walk(fs[i].contentWindow);
          if (done) return;
        }
      } catch(e) {}
    }
    walk(window);
    return done;
  }
  // Stessa logica del tasto Play/Pausa dell'app Android: se il fuoco e' su
  // un controllo UI manda Invio, altrimenti fa play/pausa al centro video.
  function playPause(){
    var a = document.activeElement;
    if (a && a !== document.body && a !== document.documentElement && a.tagName !== 'IFRAME') {
      var n = a.tagName, r = a.getAttribute && a.getAttribute('role');
      if (n === 'A' || n === 'BUTTON' || n === 'INPUT' || n === 'SELECT' ||
          n === 'TEXTAREA' || r === 'button') {
        fireKey('Enter');
        return true;
      }
    }
    return togglePlayback();
  }
  function trailerToggle(){
    try {
      if (window.__cfTrailerOpen && typeof window.__cfTrailerToggle === 'function') {
        return !!window.__cfTrailerToggle();
      }
    } catch(e) {}
    return false;
  }
  function playerBack(){
    var handled = false;
    function walk(doc){
      try {
        var fs = doc.querySelectorAll('iframe');
        for (var i = 0; i < fs.length; i++) {
          var w = null;
          try { w = fs[i].contentWindow; } catch(e) {}
          if (w) {
            try { if (typeof w.__cfPlayerBack === 'function' && w.__cfPlayerBack()) handled = true; } catch(e) {}
          }
          try { if (fs[i].contentDocument) walk(fs[i].contentDocument); } catch(e) {}
        }
      } catch(e) {}
    }
    walk(document);
    return handled;
  }
  // (debug indicator removed)

  // niente popup/popunder
  try { window.open = function(){ return null; }; } catch(e) {}

  // blocca navigazioni verso domini esterni (ads) sovrascrivendo location
  function isExt(u){ try { var x=new URL(u, location.href); return x.hostname !== location.hostname; } catch(e){ return false; } }
  try {
    var desc = Object.getOwnPropertyDescriptor(Location.prototype, 'href');
    if (desc && desc.set) {
      var origSet = desc.set;
      Object.defineProperty(Location.prototype, 'href', {
        get: desc.get,
        set: function(v){ if (isExt(v)) return; origSet.call(this, v); }
      });
    }
  } catch(e) {}
  try {
    var origAssign = Location.prototype.assign;
    Location.prototype.assign = function(v){ if (isExt(v)) return; return origAssign.call(this, v); };
  } catch(e) {}
  try {
    var origReplace = Location.prototype.replace;
    Location.prototype.replace = function(v){ if (isExt(v)) return; return origReplace.call(this, v); };
  } catch(e) {}

  var cfExiting = false;
  function exitApp(){
    if (cfExiting) return;
    cfExiting = true;
    try { window.__cfDbg('EXIT app'); } catch(e) {}
    // Salva subito l'ultima posizione del player (localStorage/CFAndroid)
    // prima di terminare davvero l'app.
    try { relayMsg('CF_SAVE_PROGRESS'); } catch(e) {}
    setTimeout(function(){
      try { if (window.parent && window.parent !== window) window.parent.postMessage({cf:'exit'}, '*'); } catch(e) {}
      try { if (window.top && window.top !== window) window.top.postMessage({cf:'exit'}, '*'); } catch(e) {}
      try {
        if (typeof tizen !== 'undefined' && tizen.application && tizen.application.getCurrentApplication) {
          tizen.application.getCurrentApplication().exit();
        }
      } catch(e) {}
    }, 260);
  }
  window.__cfExitApp = exitApp;

  function goBack(){
    if (isPlayerPage() && playerBack()) return;
    try {
      if (window.__cfCloseGenre && window.__cfCloseGenre()) return;
      if (window.__cfCloseSeason && window.__cfCloseSeason()) return;
      if (window.__cfCloseModal && window.__cfCloseModal()) return;
    } catch(e) {}
    try {
      var sb = document.querySelector('.sidebar-content');
      if (sb) {
        var s = getComputedStyle(sb);
        var r = sb.getBoundingClientRect();
        if (s.visibility !== 'hidden' && s.display !== 'none' && r.right > 4 && r.width > 4) {
          var t = document.querySelector('.navbar-toggler');
          if (t) { t.click(); return; }
        }
      }
    } catch(e) {}
    try {
      if (typeof window.__cfSmartBack === 'function' && window.__cfSmartBack()) return;
    } catch(e) {}
    exitApp();
  }

  // tasti del telecomando -> nomi standard usati da page.js
  var MAP = {'Left':'ArrowLeft','Right':'ArrowRight','Up':'ArrowUp','Down':'ArrowDown',
             'Return':'Enter','OK':'Enter','Select':'Enter'};
  var CODEMAP = {37:'ArrowLeft',38:'ArrowUp',39:'ArrowRight',40:'ArrowDown',13:'Enter'};
  var STD = {'ArrowLeft':1,'ArrowRight':1,'ArrowUp':1,'ArrowDown':1,'Enter':1,' ':1};
  var CODES = {'ArrowLeft':37,'ArrowUp':38,'ArrowRight':39,'ArrowDown':40,'Enter':13,' ':32};
  function fireKey(k) {
    if (!k) return;
    if (k === 'Back') { goBack(); return; }
    var ev;
    try {
      ev = new KeyboardEvent('keydown', {key:k, code:k, keyCode:CODES[k]||0, which:CODES[k]||0,
        bubbles:true, cancelable:true});
    } catch (err) {
      ev = document.createEvent('KeyboardEvent');
      ev.initKeyboardEvent('keydown', true, true, window, k, 0, '', false, '');
    }
    document.dispatchEvent(ev);
  }
  document.addEventListener('keydown', function(e){
    try { var ae = document.activeElement; window.__cfDbg('K key=' + e.key + ' kc=' + e.keyCode + ' tag=' + (ae && ae.tagName) + ' href=' + ((ae && ae.getAttribute && ae.getAttribute('href')) || '') + ' text=' + ((ae && (ae.innerText || ae.textContent)) || '').replace(/\s+/g,' ').slice(0,40)); } catch(err) {}
    if (e.key === 'XF86Back' || e.key === 'Back' || e.key === 'BrowserBack' ||
        e.key === 'GoBack' || e.keyCode === 10009 || e.keyCode === 461 || e.keyCode === 27) {
      e.preventDefault(); e.stopPropagation();
      if (!isSiteTop()) {
        try { siteTopWin().postMessage({cfKey:'Back'}, '*'); return; } catch(err) {}
      }
      goBack(); return;
    }
    var _media = (e.keyCode === 415 || e.keyCode === 19 || e.keyCode === 10252 || isMediaKey(e.key));
    var _menu = (e.keyCode === 319 || e.keyCode === 82 || isMenuKey(e.key));
    var _pk = MAP[e.key] || CODEMAP[e.keyCode] || e.key;
    if (isPlayerPage()) {
      if (!isSiteTop()) {
        // Bridge nel frame del player gestisce gia' il tasto (ha chiamato
        // preventDefault); qui inoltriamo solo quelli che non ha gestito.
        if (e.defaultPrevented) return;
        var _fwd = _media ? 'PlayPause' : (_menu ? 'Menu' :
          (isEnterKey(_pk) ? 'Enter' : (_pk === 'ArrowLeft' || _pk === 'ArrowRight' ||
           _pk === 'ArrowUp' || _pk === 'ArrowDown' ? _pk : '')));
        if (_fwd) {
          try { siteTopWin().postMessage({cfKey:_fwd}, '*'); } catch(err) {}
          e.preventDefault(); e.stopPropagation();
          return;
        }
        return;
      }
      if (_media) {
        playPause();
        e.preventDefault(); e.stopPropagation();
        window.__cfDbg('PKEY playpause');
        return;
      }
      if (_menu) {
        relayDir('server');
        e.preventDefault(); e.stopPropagation();
        window.__cfDbg('PKEY server');
        return;
      }
      if (isEnterKey(_pk)) {
        if (playerControlsActive) relayDir('enter'); else playPause();
        e.preventDefault(); e.stopPropagation();
        window.__cfDbg('PKEY enter controls=' + playerControlsActive);
        return;
      }
      var _pdir = playerDir(_pk);
      if (_pdir) {
        relayDir(_pdir);
        e.preventDefault(); e.stopPropagation();
        window.__cfDbg('PKEY ' + _pdir);
        return;
      }
    } else if (isSiteTop() && (_media || isEnterKey(_pk)) && trailerToggle()) {
      e.preventDefault(); e.stopPropagation();
      return;
    }
    if (STD[e.key]) return; // evento standard: lo gestisce gia' page.js
    var k = MAP[e.key] || CODEMAP[e.keyCode] || null;
    if (!k) return;
    e.preventDefault(); e.stopPropagation();
    fireKey(k);
  }, true);

  // tasti inoltrati dal widget esterno (quando il focus non e' nell'iframe)
  window.addEventListener('message', function(e){
    var d = e && e.data;
    if (!d) return;
    if (d.cfKey) {
      var _ck = d.cfKey;
      if (_ck === 'Back') {
        if (!isSiteTop()) { try { siteTopWin().postMessage({cfKey:'Back'}, '*'); return; } catch(err) {} }
        if (isPlayerPage() && playerBack()) return;
        fireKey('Back'); return;
      }
      if (!isSiteTop()) {
        try { siteTopWin().postMessage({cfKey:_ck}, '*'); } catch(err) {}
        return;
      }
      if (isPlayerPage()) {
        if (isMediaKey(_ck)) { playPause(); window.__cfDbg('PKEY playpause'); return; }
        if (isMenuKey(_ck) || _ck === 'Server') { relayDir('server'); window.__cfDbg('PKEY server'); return; }
        if (isEnterKey(_ck)) {
          if (playerControlsActive) relayDir('enter'); else playPause();
          window.__cfDbg('PKEY enter controls=' + playerControlsActive);
          return;
        }
        var _md = playerDir(_ck);
        if (_md) { relayDir(_md); window.__cfDbg('PKEY ' + _md); return; }
      } else if ((isMediaKey(_ck) || isEnterKey(_ck)) && trailerToggle()) {
        return;
      }
      fireKey(_ck);
    }
    else if (d.cf === 'back') {
      if (!isSiteTop()) { try { siteTopWin().postMessage({cf:'back'}, '*'); return; } catch(err) {} }
      if (isPlayerPage() && playerBack()) return;
      goBack();
    }
  });

  document.addEventListener('click', function(e){
    try { var ct = e.target; window.__cfDbg('CLICK tag=' + (ct && ct.tagName) + ' href=' + ((ct && ct.closest && ct.closest('a[href]') && ct.closest('a[href]').getAttribute('href')) || '')); } catch(err) {}
  }, true);

  // tieni il fuoco sul documento principale (non nel player)
  setInterval(function(){
    if (isPlayerPage()) return;
    var a = document.activeElement;
    if (a && a.tagName === 'IFRAME') { try { a.blur(); document.body.focus(); } catch(e) {} }
  }, 400);

  // blocca submit di form verso domini esterni
  document.addEventListener('submit', function(e){
    var f = e.target;
    var action = (f && f.getAttribute) ? (f.getAttribute('action') || '') : '';
    if (!action) return;
    var u; try { u = new URL(action, location.href); } catch(err){ return; }
    if (u.hostname === location.hostname) return;
    e.preventDefault(); e.stopPropagation();
  }, true);

  // watchdog: se la pagina naviga verso un dominio esterno, torna indietro
  (function(){
    var last = location.href;
    setInterval(function(){
      if (location.href !== last) {
        try {
          var u = new URL(location.href);
          if (u.hostname !== ORIG_HOST && u.hostname !== '' ) {
            // navigazione esterna: annulla
            history.back();
          }
        } catch(e) {}
        last = location.href;
      }
    }, 300);
  })();

  // blocca top-level navigation verso domini esterni (ads)
  window.addEventListener('beforeunload', function(e){
    // se la destinazione e' esterna, annulla
    if (window.__cfBlockNav) {
      e.preventDefault();
      e.returnValue = '';
      return '';
    }
  });
  // segna come bloccato di default; i click legittimi sbloccano brevemente
  window.__cfBlockNav = true;
  document.addEventListener('click', function(e){
    var a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
    if (!a) return;
    var h = a.getAttribute('href') || '';
    var u; try { u = new URL(h, location.href); } catch(err){ return; }
    if (u.hostname === location.hostname) {
      window.__cfBlockNav = false;
      setTimeout(function(){ window.__cfBlockNav = true; }, 1000);
    }
  }, true);

  // blocca la navigazione verso domini pubblicitari
  document.addEventListener('click', function(e){
    var a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
    if (!a) return;
    var h = a.getAttribute('href') || '';
    if (!h || h.charAt(0) === '#' || h.indexOf('javascript:') === 0) return;
    var u; try { u = new URL(h, location.href); } catch(err) { return; }
    if (u.hostname === location.hostname) return;
    if (/(^|\.)vixcloud\.cc$/.test(u.hostname)) return;
    e.preventDefault(); e.stopPropagation();
  }, true);

  // rimuove iframe/script pubblicitari
  var ALLOW = /(^|\.)((vixcloud\.cc)|(streamingunity\.day)|(youtube\.com)|(youtube-nocookie\.com)|(ytimg\.com)|(googlevideo\.com)|(127\.0\.0\.1)|(192\.168\.\d+\.\d+))$/;
  function adClean(){
    try {
      var fs = document.querySelectorAll('iframe');
      for (var i=0;i<fs.length;i++){
        var f=fs[i], src=f.getAttribute('src')||'';
        if (!src || src.indexOf('about:')===0) continue;
        var u; try { u = new URL(src, location.href); } catch(e){ continue; }
        if (u.hostname === location.hostname || ALLOW.test(u.hostname)) continue;
        f.remove();
      }
      var ss = document.querySelectorAll('script[src]');
      for (var j=0;j<ss.length;j++){
        var sc=ss[j], s2=sc.getAttribute('src')||'';
        var u2; try { u2 = new URL(s2, location.href); } catch(e){ continue; }
        if (u2.hostname === location.hostname || ALLOW.test(u2.hostname)) continue;
        sc.remove();
      }
    } catch(e) {}
  }
  setInterval(adClean, 800);

  // (pulsante Indietro rimosso a richiesta)

  // heartbeat verso il parent (per il watchdog anti-pubblicita')
  setInterval(function(){
    try { parent.postMessage({cf:'hb', url: location.href}, '*'); } catch(e) {}
  }, 1500);
})();