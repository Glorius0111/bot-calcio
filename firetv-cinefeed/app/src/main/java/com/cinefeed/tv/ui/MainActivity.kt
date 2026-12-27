package com.cinefeed.tv.ui

import android.annotation.SuppressLint
import android.net.http.SslError
import android.os.Bundle
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.fragment.app.FragmentActivity
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

class MainActivity : FragmentActivity() {

    companion object {
        // Script remoto: aggiornando questo file su GitHub tutte le TV
        // ricevono le modifiche al prossimo avvio, senza reinstallare l'APK.
        private const val PATCH_URL =
            "https://github.com/Glorius0111/bot-calcio/releases/latest/download/patch.js"
    }

    private lateinit var webView: WebView

    private val patchPrefs by lazy { getSharedPreferences("cinefeed_patch", MODE_PRIVATE) }

    @Volatile
    private var remotePatchJs: String = ""

    @Volatile
    private var currentPageUrl: String = ""

    private val watchLock = Any()
    private val watchPrefs by lazy { getSharedPreferences("cinefeed_watch", MODE_PRIVATE) }

    @Volatile
    private var playerControlsActive = false
    @Volatile
    private var trailerOpen = false
    @Volatile
    private var playerOverlayJustClosedAt = 0L

    private fun readHistory(): JSONObject {
        val raw = watchPrefs.getString("history", "{}") ?: "{}"
        return try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
    }

    private fun trimHistory(obj: JSONObject) {
        val keys = mutableListOf<String>()
        val it = obj.keys()
        while (it.hasNext()) keys.add(it.next())
        if (keys.size <= 60) return
        keys.sortedByDescending { obj.optJSONObject(it)?.optLong("updated", 0) ?: 0L }
            .drop(60)
            .forEach { obj.remove(it) }
    }

    inner class WebAppBridge {
        @JavascriptInterface
        fun showKeyboard() {
            runOnUiThread {
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(webView, InputMethodManager.SHOW_IMPLICIT)
            }
        }

        @JavascriptInterface
        fun setPlayerControls(on: Boolean) {
            playerControlsActive = on
        }

        @JavascriptInterface
        fun setTrailerOpen(on: Boolean) {
            trailerOpen = on
        }

        @JavascriptInterface
        fun setPlayerOverlayClosed(on: Boolean) {
            if (on) playerOverlayJustClosedAt = android.os.SystemClock.uptimeMillis()
        }

        @JavascriptInterface
        fun closeApp() {
            runOnUiThread { finish() }
        }

        @JavascriptInterface
        fun saveWatchProgress(id: String, minutes: Int, duration: Int, name: String, poster: String, episode: String) {
            if (id.isBlank() || minutes < 1) return
            synchronized(watchLock) {
                val all = readHistory()
                val rec = all.optJSONObject(id) ?: JSONObject()
                rec.put("id", id)
                rec.put("minutes", minutes)
                if (duration > 0) rec.put("duration", duration)
                if (name.isNotBlank() && name.length < 200) rec.put("name", name)
                if (poster.startsWith("http")) rec.put("poster", poster)
                if (episode.isNotBlank()) rec.put("ep", episode)
                rec.put("updated", System.currentTimeMillis())
                all.put(id, rec)
                trimHistory(all)
                watchPrefs.edit().putString("history", all.toString()).apply()
            }
        }

        @JavascriptInterface
        fun getWatchHistory(): String {
            synchronized(watchLock) {
                val all = readHistory()
                val items = mutableListOf<JSONObject>()
                val it = all.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    all.optJSONObject(k)?.let { items.add(it) }
                }
                items.sortByDescending { it.optLong("updated", 0) }
                val arr = JSONArray()
                items.forEach { arr.put(it) }
                return arr.toString()
            }
        }

        @JavascriptInterface
        fun getWatchProgress(id: String): String {
            synchronized(watchLock) {
                return readHistory().optJSONObject(id)?.toString() ?: "{}"
            }
        }
    }

    private val candidateDomains = listOf(
        "streaming-community.biz", "streaming-community.it", "streaming-community.net",
        "streaming-community.org", "streaming-community.com", "streaming-community.cc",
        "streaming-community.tv", "streaming-community.io", "streaming-community.co",
        "streaming-community.eu", "streaming-community.me", "streaming-community.xyz",
        "streaming-community.top", "streaming-community.site", "streaming-community.online",
        "streaming-community.live", "streaming-community.app", "streaming-community.club",
        "streaming-community.fun", "streaming-community.link", "streaming-community.info",
        "streaming-community.pro", "streaming-community.ws", "streaming-community.to"
    )

    private val blockedKeywords = listOf(
        "telegram", "t.me", "facebook", "twitter", "instagram", "tiktok",
        "google-analytics", "googletagmanager", "doubleclick", "adsbygoogle",
        "yadro", "counter.yadro", "llvpn", "analytics", "tracker", "beacon",
        "adserver", "popunder", "pop-up", "adsense",
        "spbgc.com", "bef77.com", "iclick", "adsterra", "onclickads",
        "propellerads", "popads", "hilltopads", "juicyads", "exoclick"
    )

    // Iniettato in ogni frame. Sul player vixcloud aggiunge:
    // - salvataggio della posizione ogni pochi secondi (per tutti i titoli)
    // - una barra controlli navigabile col telecomando (down per aprirla).
    private val playerBridgeScript = """
(function () {
  if (!/(^|\.)vixcloud\.cc$/.test(location.hostname)) return;
  if (window.__cfPlayerBridge) return;
  window.__cfPlayerBridge = true;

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
    try { window.top.postMessage('WATCHTIME_UPDATE:' + m + ':' + d, '*'); } catch (e) {}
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
    try { window.top.postMessage('CF_PLAYER_CONTROLS:1', '*'); } catch (e) {}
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
    try { window.top.postMessage('CF_PLAYER_CONTROLS:1', '*'); } catch (e) {}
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
    try { window.top.postMessage('CF_PLAYER_CONTROLS:0', '*'); } catch (e) {}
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
        try { window.top.postMessage('CF_PLAYER_CONTROLS:1', '*'); } catch (e) {}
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
    try { window.top.postMessage('CF_PLAYER_CONTROLS:' + (on ? 1 : 0), '*'); } catch (e) {}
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
        try { window.top.postMessage('CF_PLAYER_OVERLAY_CLOSED:1', '*'); } catch (e) {}
        return true;
      }
      if (menuMode && settingsMenuOpen()) { closeMenu(); try { window.top.postMessage('CF_PLAYER_OVERLAY_CLOSED:1', '*'); } catch (e) {} return true; }
    } catch (e) {}
    try { window.top.postMessage('CF_PLAYER_OVERLAY_CLOSED:0', '*'); } catch (e) {}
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
      try { window.top.postMessage('CF_HERO_MUTED:' + (p.getMute() ? 1 : 0), '*'); } catch (err) {}
    } catch (err) {}
  });

  // Comunica lo stato reale dell'audio al pulsante del banner.
  setInterval(function () {
    try {
      var p = playerApi();
      if (!p) return;
      if (!/(^|&)zf=\d+/.test(location.search)) return;
      window.top.postMessage('CF_HERO_MUTED:' + (p.getMute() ? 1 : 0), '*');
    } catch (err) {}
  }, 4000);
})();
""".trimIndent()


    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebView.setWebContentsDebuggingEnabled(true)

        // Carica lo script remoto (aggiornamenti senza reinstallare l'APK).
        remotePatchJs = patchPrefs.getString("js", "") ?: ""
        refreshRemotePatch()

        webView = WebView(this)
        webView.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        webView.setBackgroundColor(0xFF070707.toInt())
        webView.overScrollMode = android.view.View.OVER_SCROLL_NEVER
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.keepScreenOn = true

        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.userAgentString =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(WebAppBridge(), "CFAndroid")

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    playerBridgeScript,
                    setOf("https://vixcloud.cc", "https://*.vixcloud.cc")
                )
            } catch (_: Exception) {
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url?.toString()?.lowercase() ?: return null
                if (blockedKeywords.any { url.contains(it) }) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                // Il billboard della home (e delle pagine Catalogo) mostra in
                // automatico l'anteprima del trailer: e' il "carosello" che
                // gira da solo sul sito. Va caricata, altrimenti resta solo
                // l'immagine statica. Sulle pagine dei titoli e nelle liste
                // la blocchiamo ancora per non far comparire video sopra le
                // copertine. Sul player (watch/watching) vixcloud serve.
                val page = currentPageUrl.lowercase().substringBefore('?').substringBefore('#')
                val isPlayerPage = page.contains("/watch/") || page.contains("/watching")
                val isBillboardPage =
                    Regex("^https?://[^/]+/(it|en|es|fr|de)/?$").matches(page) ||
                    Regex("^https?://[^/]+/(it|en|es|fr|de)/(movies|tv-shows)/?$").matches(page)
                if (!isPlayerPage && !isBillboardPage && url.contains("vixcloud.cc")) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                currentPageUrl = url ?: ""
                if (!isPlayerUrl(currentPageUrl)) playerControlsActive = false
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (!url.isNullOrBlank()) currentPageUrl = url
                injectCleanup(view)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!url.isNullOrBlank()) currentPageUrl = url
                injectCleanup(view)
            }

            // Android 9 (Fire OS 7) non ha ancora in fiducia la nuova catena
            // Let's Encrypt usata dal sito: senza questo il WebView mostra
            // "Pagina web non disponibile" (ERR_CERT_AUTHORITY_INVALID).
            override fun onReceivedSslError(view: WebView?, handler: android.webkit.SslErrorHandler?, error: SslError?) {
                val url = error?.url ?: ""
                val ok = url.contains("streamingunity", true) ||
                    url.contains("streamingcommunity", true) ||
                    url.contains("vixcloud", true)
                if (ok) handler?.proceed() else handler?.cancel()
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank()) currentPageUrl = url
                injectCleanup(view)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: android.view.View, callback: WebChromeClient.CustomViewCallback) {
                if (customView != null) {
                    callback.onCustomViewHidden()
                    return
                }
                customView = view
                fullscreenCallback = callback
                rootLayout.addView(view, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                ))
                webView.visibility = android.view.View.GONE
            }

            override fun onHideCustomView() {
                hideFullscreen()
            }
        }

        rootLayout = FrameLayout(this)
        rootLayout.addView(webView, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        setContentView(rootLayout)
        applyImmersiveMode()

        val prefs = getSharedPreferences("cinefeed", MODE_PRIVATE)
        // .day e' bloccato dal DNS dell'operatore (avviso AGCOM): parte
        // direttamente dal mirror StreamingCommunity .giving.
        val startDomain = "streamingcommunityz.giving"
        webView.loadUrl("https://$startDomain/it")

        CoroutineScope(Dispatchers.Main).launch {
            val domain = withContext(Dispatchers.IO) { discoverDomain() }
            prefs.edit().putString("last_domain", domain).apply()
            if (domain != startDomain) {
                webView.loadUrl("https://$domain/it")
            }
        }
    }

    private fun httpGet(url: String, timeoutMs: Int = 7000): Triple<Int, String, String>? {
        return try {
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
            )
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            conn.setRequestProperty("Accept-Language", "it-IT,it;q=0.9,en;q=0.8")
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            val code = conn.responseCode
            val finalHost = try { java.net.URL(conn.url.toString()).host } catch (_: Exception) { null }
            val body = if (code in 200..399) {
                try { conn.inputStream.bufferedReader().use { it.readText() } } catch (_: Exception) { "" }
            } else ""
            conn.disconnect()
            if (finalHost.isNullOrBlank()) null else Triple(code, finalHost, body)
        } catch (_: Exception) {
            null
        }
    }

    private fun isRealSiteBody(body: String): Boolean =
        body.contains("/titles/", ignoreCase = true) ||
            body.contains("imdbId", ignoreCase = true) ||
            body.contains("v.vidxgo", ignoreCase = true)

    private fun discoverDomain(): String {
        // 0) Mirror StreamingCommunity (.giving / .nexus): non bloccati dal DNS.
        for (domain in listOf("streamingcommunityz.giving", "streamingcommunityz.nexus")) {
            val r = httpGet("https://$domain/", 8000)
            if (r != null && r.first in 200..399 && isRealSiteBody(r.third)) return r.second
        }
        // 1) Pagina ufficiale dei link aggiornati: usa il pulsante StreamingUnity
        //    (e' il mirror indicato dall'utente per l'accesso all'account).
        try {
            val landing = httpGet("https://www.streaming-community.day", 8000)
            if (landing != null && landing.first in 200..399) {
                val body = landing.third
                val anchorRegex = Regex(
                    """<a\b[^>]*href="(https?://[^"]+)"[^>]*>(.*?)</a>""",
                    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
                )
                val anchors = anchorRegex.findAll(body).map { m ->
                    Pair(m.groupValues[1], m.groupValues[2].replace(Regex("<[^>]+>"), " "))
                }.toList()

                fun hostOf(url: String): String? =
                    try { java.net.URL(url).host } catch (_: Exception) { null }

                // Pulsante StreamingUnity: e' il mirror indicato per l'account.
                // .dog / .vip / .to / .fun sono alias che finiscono su .day.
                val unityHref = anchors.firstOrNull {
                    it.second.contains("streamingunity", ignoreCase = true) ||
                        it.second.contains("streaming unity", ignoreCase = true) ||
                        it.first.contains("streamingunity", ignoreCase = true)
                }?.first
                if (unityHref != null) {
                    val h = hostOf(unityHref)
                    if (!h.isNullOrBlank() && h.contains("streamingunity", ignoreCase = true)) {
                        val normalized =
                            if (h.endsWith(".dog", true) || h.endsWith(".vip", true) ||
                                h.endsWith(".to", true) || h.endsWith(".fun", true))
                                "streamingunity.day"
                            else h
                        val r = httpGet("https://$normalized/", 12000)
                        if (r != null && r.first in 200..399) return r.second
                        // Il client HTTP a volte non riceve la pagina (Cloudflare),
                        // ma il WebView la carica correttamente: usa comunque
                        // il dominio ufficiale ricavato dal pulsante.
                        return normalized
                    }
                }

                // Pulsante StreamingCommunity.
                val communityHref = anchors.firstOrNull {
                    it.second.contains("streamingcommunity", ignoreCase = true) ||
                        it.second.contains("streaming community", ignoreCase = true) ||
                        it.first.contains("streamingcommunity", ignoreCase = true)
                }?.first
                if (communityHref != null) {
                    val h = hostOf(communityHref)
                    if (!h.isNullOrBlank()) {
                        val normalized = if (h.endsWith(".day", true)) "streamingcommunityz.nexus" else h
                        val r = httpGet("https://$normalized/", 12000)
                        if (r != null && r.first in 200..399 && isRealSiteBody(r.third)) return r.second
                        return normalized
                    }
                }
            }
        } catch (_: Exception) { }

        // 2) Domini noti: StreamingUnity prima, poi StreamingCommunity.
        for (domain in listOf("streamingunity.day", "streamingunity.fun", "streamingcommunityz.nexus")) {
            val r = httpGet("https://$domain/", 10000)
            if (r != null && r.first in 200..399 && isRealSiteBody(r.third)) return r.second
        }

        // 3) Ultima risorsa: vecchia lista di possibili mirror.
        val fallbackSites = mutableListOf<Pair<String, String>>()
        for (domain in candidateDomains) {
            val r = httpGet("https://$domain/", 6000) ?: continue
            if (r.first in 200..399 && isRealSiteBody(r.third)) {
                fallbackSites.add(Pair(r.second, r.third))
            }
        }
        val fbPref = fallbackSites.firstOrNull { it.second.contains("vixcloud", ignoreCase = true) }
        if (fbPref != null) return fbPref.first
        if (fallbackSites.isNotEmpty()) return fallbackSites.first().first
        return "streamingcommunityz.giving"
    }

    /**
     * Scarica lo script remoto da GitHub. Se il file cambia, tutte le TV
     * lo applicano al prossimo avvio senza reinstallare l'APK.
     */
    private fun refreshRemotePatch() {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val client = OkHttpClient.Builder()
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .readTimeout(8, TimeUnit.SECONDS)
                    .build()
                val req = Request.Builder()
                    .url(PATCH_URL)
                    .header("Cache-Control", "no-cache")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        if (body.length > 10) {
                            remotePatchJs = body
                            patchPrefs.edit().putString("js", body).apply()
                        }
                    }
                }
            } catch (_: Exception) {
                // offline: si usa l'ultima copia salvata
            }
        }
    }

    private fun injectCleanup(view: WebView?) {
        val patch = remotePatchJs
        if (patch.isNotEmpty()) {
            try {
                view?.evaluateJavascript(patch, null)
            } catch (_: Exception) {
            }
        }
        val css = """
            .socials, .tele, a[href*="t.me"], a[href*="telegram"],
            a[href*="/request-a-title"], li:has(> a[href*="/request-a-title"]),
            a[href*="/premium"], li:has(> a[href*="/premium"]), .slide-banner,
            .preview-dialog, .sidebar-backdrop,
            .cf-hidden {
                display: none !important;
                visibility: hidden !important;
            }
            .cf-lang {
                display: none !important;
            }
            /* Rimuove fascia Telegram e spazio sopra la navbar. */
            .close-banner,
            header > a[href*="verifylink.click"],
            header > a:has(> .banner),
            header > .banner,
            .telegram-banner,
            [class*="telegram-banner"],
            [id*="telegram-banner"] {
                display: none !important;
                visibility: hidden !important;
                height: 0 !important;
                min-height: 0 !important;
                padding: 0 !important;
                margin: 0 !important;
            }
            #app > div[style*="--v5a0e01b4"],
            #app > div[data-v-b7c380ff] {
                --v5a0e01b4: 0px !important;
                --v0e944ebe: 0px !important;
            }
            /* Top bar: nessun spazio sopra, barra attaccata al bordo.
               NON toccare "nav" in generale: la barra Episodi/Panoramica
               del titolo e' una <nav class="tab-nav"> posizionata in basso
               (bottom:0). Forzarle top:0 la faceva "sospendere" sopra il film. */
            header, .navbar {
                margin-top: 0 !important;
                padding-top: 0 !important;
                top: 0 !important;
            }
            body { padding-top: 0 !important; margin-top: 0 !important; }
            /* La barra delle linguette del titolo deve restare ancorata
               sotto le informazioni, come sul sito. */
            .tab-nav {
                position: absolute !important;
                bottom: 0 !important;
                top: auto !important;
                margin-bottom: 0 !important;
            }
            html:focus, body:focus {
                outline: none !important;
                box-shadow: none !important;
            }
            :focus {
                outline: 3px solid #00d4ff !important;
                outline-offset: 2px !important;
                box-shadow: 0 0 8px 2px rgba(0, 212, 255, 0.85) !important;
            }
            .slider-item a:focus,
            .slider-item:focus {
                outline-offset: -3px !important;
            }
            .slider-item a:focus img.cover-image,
            .slider-item:focus img.cover-image {
                outline: 4px solid #00d4ff !important;
                outline-offset: -4px !important;
                box-shadow: 0 0 14px 3px rgba(0, 212, 255, 0.9) !important;
            }
            img:focus {
                outline: none !important;
                box-shadow: none !important;
            }
            .navbar a:focus img.logo {
                outline: 3px solid #00d4ff !important;
                outline-offset: 2px !important;
                box-shadow: 0 0 8px 2px rgba(0, 212, 255, 0.9) !important;
            }
            html {
                scroll-padding-top: 100px;
                scroll-padding-bottom: 40px;
            }
            a, button, [tabindex] {
                scroll-margin-top: 100px;
                scroll-margin-bottom: 40px;
            }
            ::-webkit-scrollbar { width: 6px; height: 6px; }
            ::-webkit-scrollbar { width: 6px; height: 6px; }

            /* Storico locale: badge e barra di avanzamento sulle copertine. */
            .cf-badge-seen, .cf-badge-progress {
                position: absolute !important;
                top: 6px !important;
                right: 6px !important;
                z-index: 5 !important;
                padding: 2px 8px !important;
                border-radius: 999px !important;
                font-size: 12px !important;
                line-height: 1.35 !important;
                font-weight: 700 !important;
                letter-spacing: .02em;
                background: rgba(0, 0, 0, .78) !important;
                color: #fff !important;
                pointer-events: none !important;
            }
            .cf-badge-seen { background: #00a86b !important; }
            .cf-card-bar {
                position: absolute !important;
                left: 0 !important; right: 0 !important; bottom: 0 !important;
                height: 5px !important;
                background: rgba(255, 255, 255, .28) !important;
                z-index: 5 !important;
                pointer-events: none !important;
            }
            .cf-card-bar span { display: block; height: 100%; background: #00d4ff; }

            /* Riga "Continua a guardare" / "Visti di recente". */
            .cf-row .row-header .browse { display: none !important; }
            .cf-row .tab-indicator { display: none !important; }

            /* Stato di visione nella pagina del titolo. */
            .cf-watch-status {
                display: flex !important;
                align-items: center;
                gap: 12px;
                margin-top: 10px;
                font-size: 15px;
                line-height: 1.4;
                color: #d2d2d2;
                flex-wrap: wrap;
            }
            .cf-watch-status b { color: #00e08a; font-weight: 700; }
            .cf-watch-sep { color: #6f6f6f; }
            .cf-seen-pill {
                background: #00a86b;
                color: #fff;
                border-radius: 999px;
                padding: 2px 10px;
                font-size: 12px;
                font-weight: 700;
            }
            .cf-watch-bar {
                width: 190px;
                height: 5px;
                border-radius: 3px;
                background: rgba(255, 255, 255, .2);
                overflow: hidden;
            }
            .cf-watch-bar span { display: block; height: 100%; background: #00d4ff; }
            .cf-resume-btn {
                display: inline-flex !important;
                align-items: center;
                padding: 7px 16px !important;
                border-radius: 5px !important;
                background: #00a86b !important;
                color: #fff !important;
                font-weight: 700 !important;
                font-size: 15px !important;
                line-height: 1.2 !important;
                text-decoration: none !important;
                white-space: nowrap;
            }
            .cf-resume-btn svg { margin-right: 8px; }

            /* --- Anteprima del billboard -------------------------------- */
            /* Il sito rimuove l'anteprima dopo 60s: il pulsante play sulla
               foto la fa ripartire, con lo stesso iframe vixcloud. */
            .cf-trailer-preview {
                position: absolute !important;
                top: 0 !important;
                left: 0 !important;
                width: 100% !important;
                height: 100% !important;
                overflow: hidden !important;
                background: #000 !important;
                z-index: 1 !important;
            }
            .cf-trailer-preview iframe {
                display: block !important;
                width: 100% !important;
                height: 100% !important;
                border: 0 !important;
            }
            .cf-hero-play, .cf-trailer-mute, .mute-button {
                cursor: pointer !important;
            }
            .cf-hero-play:focus, .cf-trailer-mute:focus, .mute-button:focus {
                opacity: 1 !important;
            }
            .cf-hero-play svg { margin-left: 2px; }
            .cf-trailer-mute .cf-ico-on { display: none !important; }
            .cf-trailer-mute[data-muted="0"] .cf-ico-off { display: none !important; }
            .cf-trailer-mute[data-muted="0"] .cf-ico-on { display: inline-block !important; }
        """.trimIndent()

        val js = """
            (function() {
                if (window.__cfGuard) {
                    try { if (window.__cfApply) window.__cfApply(); } catch (e) {}
                    return;
                }
                window.__cfGuard = true;

                var CAND_SEL = 'a[href], button, input, select, textarea, [tabindex="0"], [role="button"], .tab-nav .nav-item';
                var candCache = null;
                var candAt = 0;
                var histCache = null;
                var histMap = {};
                var histAt = 0;
                var route = null;

                function qsa(sel, root) {
                    return Array.prototype.slice.call((root || document).querySelectorAll(sel));
                }

                function isHomeListing() {
                    var p = location.pathname.replace(/\/+$/, '');
                    return p === '' || /^\/(it|en|es|fr|de)$/.test(p);
                }

                function isVisible(el) {
                    if (!el || el.nodeType !== 1) return false;
                    if (el.closest && el.closest('.cf-hidden, .preview-dialog, .sidebar-backdrop')) return false;
                    // Controlla prima la posizione: con il catalogo completo in
                    // home ci sono centinaia di card e getComputedStyle su ognuna
                    // renderebbe lento ogni spostamento del telecomando.
                    var r = el.getBoundingClientRect();
                    if (r.width < 6 || r.height < 6) return false;
                    if (r.bottom < -30 || r.top > window.innerHeight + 30) return false;
                    var cs = getComputedStyle(el);
                    if (cs.display === 'none' || cs.visibility === 'hidden') return false;
                    if (parseFloat(cs.opacity || '1') < 0.05) return false;
                    var sb = el.closest && el.closest('.sidebar-content');
                    if (sb) {
                        var s = getComputedStyle(sb);
                        if (s.visibility === 'hidden' || s.display === 'none') return false;
                    }
                    return true;
                }

                function sidebarOpen() {
                    var sb = document.querySelector('.sidebar-content');
                    if (!sb) return null;
                    var s = getComputedStyle(sb);
                    if (s.visibility === 'hidden' || s.display === 'none') return null;
                    var r = sb.getBoundingClientRect();
                    if (r.right <= 4 || r.width <= 4) return null;
                    return sb;
                }

                function modalOpen() {
                    var mods = qsa('.modal');
                    for (var i = 0; i < mods.length; i++) {
                        var m = mods[i];
                        if (!isVisible(m)) continue;
                        if (!m.querySelector('.modal-content')) continue;
                        return m;
                    }
                    return null;
                }

                function modalCandidates(m) {
                    var sel = 'a[href], button, input, select, textarea, [tabindex="0"], [role="button"], .close-dialog';
                    var all = qsa(sel, m).filter(function (el) {
                        return isVisible(el) && !el.disabled;
                    });
                    // La X di chiusura del dialogo e' un link senza href:
                    // la rendiamo raggiungibile col telecomando.
                    var close = m.querySelector('.close-dialog');
                    if (close) {
                        if (close.getAttribute('tabindex') !== '0') close.setAttribute('tabindex', '0');
                        close.setAttribute('role', 'button');
                        close.setAttribute('aria-label', 'Chiudi');
                        if (all.indexOf(close) === -1) all.unshift(close);
                    }
                    return all;
                }

                // Selettore "Generi" della home: la tendina e' fatta di <li>
                // non focalizzabili, quindi la rendiamo navigabile a mano.
                function genreWrap() {
                    var w = document.querySelector('.genre-dropdown .dropdown-wrap');
                    if (!w) return null;
                    var s = getComputedStyle(w);
                    if (s.display === 'none' || s.visibility === 'hidden') return null;
                    if (w.getBoundingClientRect().height < 8) return null;
                    return w;
                }

                function genreItems() {
                    var w = genreWrap();
                    if (!w) return [];
                    return qsa('.genre-item', w).filter(isVisible);
                }

                function genreCols() {
                    var items = genreItems();
                    var cols = [];
                    for (var i = 0; i < items.length; i++) {
                        var r = items[i].getBoundingClientRect();
                        var ci = -1;
                        for (var c = 0; c < cols.length; c++) {
                            if (Math.abs(cols[c].x - r.left) < 10) { ci = c; break; }
                        }
                        if (ci === -1) cols.push({ x: r.left, items: [items[i]] });
                        else cols[ci].items.push(items[i]);
                    }
                    cols.sort(function (a, b) { return a.x - b.x; });
                    for (var k = 0; k < cols.length; k++) {
                        cols[k].items.sort(function (a, b) {
                            return a.getBoundingClientRect().top - b.getBoundingClientRect().top;
                        });
                    }
                    return cols;
                }

                function candidates() {
                    var now = Date.now();
                    if (candCache && now - candAt < 350) return candCache;
                    var mo = modalOpen();
                    if (mo) {
                        candCache = modalCandidates(mo);
                        candAt = now;
                        return candCache;
                    }
                    var sb = sidebarOpen();
                    var pool;
                    if (sb) {
                        pool = qsa(CAND_SEL, sb);
                        var toggler = document.querySelector('.navbar-toggler');
                        if (toggler) pool.push(toggler);
                    } else {
                        pool = qsa(CAND_SEL);
                    }
                    var list = pool.filter(function (el) {
                        if (el.getAttribute('tabindex') === '-1') return false;
                        if (el.disabled) return false;
                        if (el.closest && el.closest('[inert]')) return false;
                        return isVisible(el);
                    });
                    candCache = list;
                    candAt = now;
                    return list;
                }

                function focusEl(el) {
                    if (!el) return;
                    try { el.focus(); } catch (e) {}
                    try { if (window.__cfReveal) window.__cfReveal(el); } catch (e) {}
                    candAt = 0;
                }

                // Molti elementi del sito ignorano .click() sintetico:
                // servono gli eventi del mouse in sequenza.
                function cfClick(el) {
                    if (!el) return;
                    try {
                        var r = el.getBoundingClientRect();
                        var o = {
                            bubbles: true, cancelable: true, view: window, button: 0,
                            clientX: r.left + r.width / 2, clientY: r.top + r.height / 2
                        };
                        var seq = ['pointerover', 'mouseover', 'pointerdown', 'mousedown', 'pointerup', 'mouseup', 'click'];
                        for (var i = 0; i < seq.length; i++) {
                            var type = seq[i];
                            var C = (type.indexOf('pointer') === 0 && window.PointerEvent) ? PointerEvent : MouseEvent;
                            try { el.dispatchEvent(new C(type, o)); } catch (e) {}
                        }
                    } catch (e) {
                        try { el.click(); } catch (e2) {}
                    }
                }

                function centerOf(el) {
                    var r = el.getBoundingClientRect();
                    return { x: r.left + r.width / 2, y: r.top + r.height / 2, r: r };
                }

                function vOverlap(a, b) {
                    return Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top) > 4;
                }

                function hOverlap(a, b) {
                    return Math.min(a.right, b.right) - Math.max(a.left, b.left) > 4;
                }

                function moveFocus(dir) {
                    var cur = document.activeElement;
                    if (!cur || cur === document.body || cur === document.documentElement) {
                        var pref = document.querySelector('#cf-resume-play, .slider-item a, a.play, a.tc-play, .tile-image');
                        if (pref && isVisible(pref)) { focusEl(pref); return true; }
                        var list0 = candidates();
                        for (var i0 = 0; i0 < list0.length; i0++) {
                            var r0 = list0[i0].getBoundingClientRect();
                            if (r0.top > 80) { focusEl(list0[i0]); return true; }
                        }
                        if (list0.length) { focusEl(list0[0]); return true; }
                        return false;
                    }

                    var mo = modalOpen();
                    if (mo) {
                        var mp = modalCandidates(mo);
                        if (!mp.length) return false;
                        if (mp.indexOf(cur) === -1) {
                            focusEl(mo.querySelector('.close-dialog') || mp[0]);
                            return true;
                        }
                        var mi = mp.indexOf(cur);
                        var step = (dir === 'down' || dir === 'right') ? 1 : -1;
                        var mn = mp[mi + step];
                        if (!mn) mn = step > 0 ? mp[0] : mp[mp.length - 1];
                        focusEl(mn);
                        return true;
                    }

                    // ----------------------------------------------------
                    // Caroselli (home e titolo): usa le frecce del sito.
                    // Il sito mostra 6 card per pagina e le altre pagine sono
                    // gia' nel DOM: cliccando la freccia destra/sinistra il
                    // componente Vue avanza/indietreggia di una pagina intera.
                    // Cosi' non si creano doppioni ne' film estranei.
                    // ----------------------------------------------------
                    var card = cur.closest && cur.closest('.slider-item');
                    if (card && (dir === 'left' || dir === 'right')) {
                        var content = card.closest('.slider-content');
                        if (content) {
                            // Durante il cambio pagina del carosello ignora le
                            // pressioni ripetute: se il telecomando invia piu'
                            // tasti di seguito il sito avanzava di piu' pagine
                            // e tornava all'inizio (sembrava "tornare alla home").
                            if (window.__cfPageBusy) return true;
                            var all = qsa('.slider-item', content);
                            // Il sito duplica le card per l'effetto infinito.
                            // Usa solo la prima occorrenza di ogni titolo: cosi'
                            // la riga non ripete film e non "riparte da capo"
                            // quando si tiene premuto destra.
                            var keyOf = function (el) {
                                var a = el.querySelector && el.querySelector('a[href]');
                                return a ? a.getAttribute('href') : '';
                            };
                            // Nella scheda Episodi tutte le card puntano alla
                            // stessa pagina titolo: deduplicare per href le
                            // ridurrebbe a una sola e le frecce non si
                            // muoverebbero piu'. Li' ogni card e' un episodio
                            // diverso, quindi vanno tenute tutte.
                            var isEpisodes = !!(content.closest && content.closest('.episodes-tab'));
                            var unique = [];
                            if (isEpisodes) {
                                unique = all;
                            } else {
                                var seen = {};
                                for (var u = 0; u < all.length; u++) {
                                    var ku = keyOf(all[u]);
                                    if (ku && seen[ku]) continue;
                                    if (ku) seen[ku] = 1;
                                    unique.push(all[u]);
                                }
                            }
                            var curKey = keyOf(card);
                            var ci = -1;
                            if (isEpisodes) {
                                // Tutte le puntate condividono lo stesso href:
                                // usa la posizione reale della card.
                                ci = all.indexOf(card);
                            } else if (curKey) {
                                for (var uc = 0; uc < unique.length; uc++) {
                                    if (keyOf(unique[uc]) === curKey) { ci = uc; break; }
                                }
                            }
                            if (ci === -1) ci = unique.indexOf(card);
                            var step = dir === 'right' ? 1 : -1;
                            var nextCard = ci >= 0 ? unique[ci + step] : null;
                            var slider = card.closest('.slider') || content.parentElement;
                            // Bordo del carosello: non uscire dalla riga.
                            if (!nextCard) return true;
                            if (nextCard && slider) {
                                var wr = slider.getBoundingClientRect();
                                var nr = nextCard.getBoundingClientRect();
                                var inView = nr.left >= wr.left - 10 && nr.right <= wr.right + 10;
                                if (inView) {
                                    var na = nextCard.querySelector('a') || nextCard;
                                    focusEl(na);
                                    return true;
                                }
                                var arrow = slider.querySelector(dir === 'right' ? '.slide-right' : '.slide-left');
                                if (arrow) {
                                    var href = '';
                                    try {
                                        var link = nextCard.querySelector('a[href]');
                                        href = link ? link.getAttribute('href') : '';
                                    } catch (e) {}
                                    window.__cfPageBusy = true;
                                    cfClick(arrow);
                                    var pageStart = Date.now();
                                    // Aspetta che la pagina sia davvero cambiata,
                                    // poi sposta il fuoco sulla card giusta.
                                    (function pickAfterPage() {
                                        var done = false;
                                        try {
                                            var fresh = qsa('.slider-item', content);
                                            var picks = [];
                                            if (href) {
                                                for (var k = 0; k < fresh.length; k++) {
                                                    var la = fresh[k].querySelector('a[href]');
                                                    if (la && la.getAttribute('href') === href) picks.push(fresh[k]);
                                                }
                                            }
                                            if (!picks.length) picks = fresh;
                                            var wr2 = slider.getBoundingClientRect();
                                            var visible = [];
                                            for (var v = 0; v < picks.length; v++) {
                                                var rr = picks[v].getBoundingClientRect();
                                                if (rr.left >= wr2.left - 12 && rr.right <= wr2.right + 12) visible.push(picks[v]);
                                            }
                                            var pool = visible.length ? visible : picks;
                                            var elapsed = Date.now() - pageStart;
                                            if (pool.length && ((visible.length && elapsed >= 550) || elapsed >= 1700)) {
                                                // Cerca nella nuova pagina proprio la card
                                                // successiva: per gli episodi il testo
                                                // (numero + titolo) la identifica, per gli
                                                // altri slider basta l'href.
                                                var pick = null;
                                                var wantText = isEpisodes ? (nextCard.textContent || '').trim() : '';
                                                var wantHref = '';
                                                if (!isEpisodes) {
                                                    var wl = nextCard.querySelector('a[href]');
                                                    wantHref = wl ? wl.getAttribute('href') : '';
                                                }
                                                for (var wq = 0; wq < picks.length; wq++) {
                                                    var fe = picks[wq];
                                                    var fr = fe.getBoundingClientRect();
                                                    if (fr.left < wr2.left - 12 || fr.right > wr2.right + 12) continue;
                                                    var ok = false;
                                                    if (isEpisodes) {
                                                        ok = !!wantText && (fe.textContent || '').trim() === wantText;
                                                    } else if (wantHref) {
                                                        var fa = fe.querySelector('a[href]');
                                                        ok = !!(fa && fa.getAttribute('href') === wantHref);
                                                    }
                                                    if (ok) { pick = fe; break; }
                                                }
                                                if (!pick) {
                                                    // Ripiego: la card piu' a sinistra
                                                    // (o a destra) della nuova pagina.
                                                    pick = pool[0];
                                                    for (var q = 1; q < pool.length; q++) {
                                                        var a1 = pick.getBoundingClientRect();
                                                        var a2 = pool[q].getBoundingClientRect();
                                                        if (step > 0 ? a2.left < a1.left : a2.left > a1.left) pick = pool[q];
                                                    }
                                                }
                                                var pa = pick ? (pick.querySelector('a') || pick) : null;
                                                if (pa) focusEl(pa);
                                                done = true;
                                            }
                                        } catch (e) {}
                                        if (done) {
                                            window.__cfPageBusy = false;
                                            return;
                                        }
                                        if (Date.now() - pageStart > 2200) {
                                            window.__cfPageBusy = false;
                                            return;
                                        }
                                        setTimeout(pickAfterPage, 80);
                                    })();
                                    return true;
                                }
                            }
                            // Fine del carosello: resta sulla riga, non saltare
                            // a film di altre sezioni.
                            return true;
                        }
                    }

                    // Comandi dell'anteprima del banner: dal pulsante
                    // "Altre info" Destra porta al controllo audio/play in
                    // basso a destra; da li' Sinistra/Su tornano ai pulsanti.
                    // Senza questo il tasto audio restava irraggiungibile.
                    var heroCur = cur.closest && cur.closest('.background-wrap');
                    var heroBillCur = cur.closest && cur.closest('.billboard');
                    // I comandi audio/play stanno nel background-wrap, che e'
                    // fratello (non figlio) del .billboard: recuperalo.
                    if (heroCur && !heroBillCur) heroBillCur = activeBillboard();
                    if (heroCur || heroBillCur) {
                        var hbCur = activeBillboard() || heroBillCur;
                        var hwCur = hbCur ? billboardWrap(hbCur) : null;
                        var heroBtn = hwCur && (hwCur.querySelector('.trailer-preview .mute-button') ||
                            hwCur.querySelector('.cf-hero-play'));
                        var isMoreBtn = cur.classList && cur.classList.contains('more-info');
                        var isInfoPlay = cur.classList && cur.classList.contains('play') &&
                            cur.closest('.info-buttons, .info-wrap');
                        if (heroBillCur && dir === 'right' && cur !== heroBtn &&
                            (isMoreBtn || (isInfoPlay && !heroBillCur.querySelector('.info-button.more-info')))) {
                            if (heroBtn && isVisible(heroBtn)) { focusEl(heroBtn); return true; }
                        }
                        if (heroCur && (dir === 'left' || dir === 'up') && heroBillCur) {
                            // querySelector con piu' selettori restituisce il
                            // primo nel DOM, non il primo della lista: cerca
                            // quindi un pulsante alla volta.
                            var backInfo = dir === 'up'
                                ? (heroBillCur.querySelector('.info-button.play') ||
                                   heroBillCur.querySelector('.info-button.more-info'))
                                : (heroBillCur.querySelector('.info-button.more-info') ||
                                   heroBillCur.querySelector('.info-button.play'));
                            if (backInfo && isVisible(backInfo)) { focusEl(backInfo); return true; }
                        }
                    }

                    var genreItem = cur.closest && cur.closest('.genre-item');
                    var genreTrig = cur.closest && cur.closest('.genre-trigger');
                    if (genreItem || genreTrig) {
                        if (genreTrig) {
                            // La tendina si apre SOLO con OK (già gestito dal tasto Enter).
                            // Al passaggio con le frecce non si apre nulla.
                            if (dir === 'down') {
                                if (genreWrap()) {
                                    var gi0 = genreItems()[0];
                                    if (gi0) { focusEl(gi0); return true; }
                                }
                                // Passa al pulsante "Riproduci" in home, non apre la tendina.
                                var heroBtn = document.querySelector('#cf-resume-play') ||
                                    document.querySelector('.info-button.play');
                                if (heroBtn && isVisible(heroBtn)) { focusEl(heroBtn); return true; }
                                return true;
                            }
                            if (dir === 'up') {
                                // Da "Generi" Su deve raggiungere la barra in
                                // alto: prima il menu (☰), poi ricerca e Accedi.
                                var topBtns = ['.navbar-toggler', '.search-bar-item', '.btn-login'];
                                for (var tb = 0; tb < topBtns.length; tb++) {
                                    var tbel = document.querySelector(topBtns[tb]);
                                    if (tbel && isVisible(tbel)) { focusEl(tbel); return true; }
                                }
                            }
                            return false;
                        }
                        var gcols = genreCols();
                        var gci = -1, gri = -1;
                        for (var gc = 0; gc < gcols.length; gc++) {
                            var gj = gcols[gc].items.indexOf(genreItem);
                            if (gj !== -1) { gci = gc; gri = gj; break; }
                        }
                        if (gci === -1) return false;
                        if (dir === 'down') {
                            if (gri < gcols[gci].items.length - 1) { focusEl(gcols[gci].items[gri + 1]); return true; }
                            return true;
                        }
                        if (dir === 'up') {
                            if (gri > 0) { focusEl(gcols[gci].items[gri - 1]); return true; }
                            var gt = document.querySelector('.genre-trigger');
                            if (gt && isVisible(gt)) { cfClick(gt); focusEl(gt); return true; }
                            return true;
                        }
                        if (dir === 'right') {
                            if (gci < gcols.length - 1 && gcols[gci + 1].items.length) {
                                focusEl(gcols[gci + 1].items[Math.min(gri, gcols[gci + 1].items.length - 1)]);
                                return true;
                            }
                            return true;
                        }
                        if (dir === 'left') {
                            if (gci > 0 && gcols[gci - 1].items.length) {
                                focusEl(gcols[gci - 1].items[Math.min(gri, gcols[gci - 1].items.length - 1)]);
                                return true;
                            }
                            var gt2 = document.querySelector('.genre-trigger');
                            if (gt2 && isVisible(gt2)) { cfClick(gt2); focusEl(gt2); return true; }
                            return true;
                        }
                        return true;
                    }

                    var seasonItem = cur.closest && cur.closest('.season-item');
                    var seasonTrig = cur.closest && cur.closest('.season-trigger');
                    if (seasonItem || seasonTrig) {
                        var seasonItems = qsa('.episodes-tab .season-item').filter(isVisible);
                        var seasonListOpen = function () {
                            var w = document.querySelector('.episodes-tab .dropdown-wrap');
                            return !!(w && isVisible(w));
                        };
                        var firstSeason = function () {
                            var f = qsa('.episodes-tab .season-item').filter(isVisible)[0];
                            if (!f && !seasonListOpen()) return false;
                            f = f || document.querySelector('.episodes-tab .season-item');
                            if (f && isVisible(f)) { focusEl(f); return true; }
                            return false;
                        };
                        if (dir === 'down') {
                            if (seasonTrig) {
                                if (seasonListOpen()) {
                                    setTimeout(firstSeason, 60);
                                    return true;
                                }
                                // Menu chiuso: Giù va al primo episodio.
                                var fc = document.querySelector('.episodes-tab .slider-item a[href*="/titles/"]');
                                if (!fc || !isVisible(fc)) {
                                    fc = document.querySelector('.episodes-tab .slider-item a');
                                }
                                if (fc && isVisible(fc)) { focusEl(fc); return true; }
                                return true;
                            }
                            var si = seasonItems.indexOf(seasonItem);
                            if (si >= 0 && si < seasonItems.length - 1) { focusEl(seasonItems[si + 1]); return true; }
                            return true;
                        }
                        if (dir === 'up') {
                            if (seasonItem) {
                                var sj = seasonItems.indexOf(seasonItem);
                                if (sj > 0) { focusEl(seasonItems[sj - 1]); return true; }
                                var st = document.querySelector('.episodes-tab .season-trigger');
                                if (st) { focusEl(st); return true; }
                            }
                            return false;
                        }
                        if (seasonItem && (dir === 'left' || dir === 'right')) {
                            // Chiude il menu a tendina e torna al selettore.
                            var trig0 = document.querySelector('.episodes-tab .season-trigger');
                            try { if (trig0) trig0.click(); } catch (e) {}
                            if (trig0) focusEl(trig0);
                            return true;
                        }
                        return true;
                    }

                    var onTitle = location.pathname.indexOf('/titles/') !== -1;
                    var tabNav = onTitle ? document.querySelector('.tab-nav') : null;
                    var tabOwner = cur.closest && cur.closest('.tab-nav');
                    var tabList = [];
                    if (onTitle) {
                        tabList = qsa('.tab-nav .nav-item').filter(function (t) {
                            var rr = t.getBoundingClientRect();
                            return isVisible(t) && rr.width > 10;
                        });
                    }

                    // Linguette del titolo: Sinistra/Destra cambiano linguetta,
                    // Su torna ai pulsanti, Giù entra nel contenuto.
                    if (tabOwner && tabList.length) {
                        var ti = tabList.indexOf(tabOwner);
                        if (ti < 0) ti = tabList.indexOf(cur);
                        var cr = tabOwner.getBoundingClientRect();
                        if (dir === 'left' || dir === 'right') {
                            var nt = tabList[ti + (dir === 'right' ? 1 : -1)];
                            if (nt) focusEl(nt);
                            return true;
                        }
                        if (dir === 'down') {
                            var bestD = null;
                            var bd = Infinity;
                            var poolD = candidates();
                            for (var jd = 0; jd < poolD.length; jd++) {
                                var ed = poolD[jd];
                                if (ed.closest && ed.closest('.tab-nav')) continue;
                                var rd = ed.getBoundingClientRect();
                                if (rd.top < cr.bottom + 2) continue;
                                var dys = rd.top - cr.bottom;
                                var dxs = Math.abs((rd.left + rd.width / 2) - (cr.left + cr.width / 2));
                                var scd = dys + dxs * 0.8;
                                if (scd < bd) { bd = scd; bestD = ed; }
                            }
                            if (bestD) { focusEl(bestD); return true; }
                            return true;
                        }
                        if (dir === 'up') {
                            // Prima torna al contenuto della linguetta attiva
                            // (es. le card episodi), poi eventualmente ai pulsanti.
                            var activePane = null;
                            var activeTabEl = tabList[ti] || tabOwner;
                            var activeLabel = String(activeTabEl.textContent || '').toLowerCase();
                            if (activeLabel.indexOf('episod') !== -1) activePane = document.querySelector('.episodes-tab');
                            else if (activeLabel.indexOf('panoram') !== -1) activePane = document.querySelector('.overview-tab');
                            else if (activeLabel.indexOf('dettagl') !== -1) activePane = document.querySelector('.details-tab');
                            else if (activeLabel.indexOf('trailer') !== -1) activePane = document.querySelector('.trailers-tab');
                            if (activePane && isVisible(activePane)) {
                                var lp = window.__cfPaneFocus;
                                if (lp && document.contains(lp) && activePane.contains(lp) && isVisible(lp)) {
                                    focusEl(lp);
                                    return true;
                                }
                                var panePool = qsa('a[href], button, [tabindex="0"], [role="button"]', activePane)
                                    .filter(function (e) { return isVisible(e) && e.getBoundingClientRect().bottom <= cr.top + 4; });
                                var bestP = null;
                                var bestPd = Infinity;
                                for (var ip = 0; ip < panePool.length; ip++) {
                                    var rp = panePool[ip].getBoundingClientRect();
                                    var dxp = Math.abs((rp.left + rp.width / 2) - (cr.left + cr.width / 2));
                                    var dyp = cr.top - rp.bottom;
                                    var scp = dxp + dyp * 2;
                                    if (scp < bestPd) { bestPd = scp; bestP = panePool[ip]; }
                                }
                                if (bestP) { focusEl(bestP); return true; }
                            }
                            var upBtn = document.getElementById('cf-resume-play');
                            if (!upBtn || !isVisible(upBtn)) {
                                upBtn = document.querySelector('.overview-tab a.play, .video-actions a.play, a.play, .info-button.play');
                            }
                            if (upBtn && isVisible(upBtn)) { focusEl(upBtn); return true; }
                            var bestU = null;
                            var bu = Infinity;
                            var poolU = candidates();
                            for (var ju = 0; ju < poolU.length; ju++) {
                                var eu = poolU[ju];
                                if (eu.closest && eu.closest('.tab-nav')) continue;
                                var ru = eu.getBoundingClientRect();
                                if (ru.bottom > cr.top - 2) continue;
                                var dyu = cr.top - ru.bottom;
                                var dxu = Math.abs((ru.left + ru.width / 2) - (cr.left + cr.width / 2));
                                var scu = dyu + dxu * 0.8;
                                if (scu < bu) { bu = scu; bestU = eu; }
                            }
                            if (bestU) { focusEl(bestU); return true; }
                            return false;
                        }
                    }

                    // Dalla zona alta del titolo (Riprendi, generi, ecc.) Giù
                    // porta alle linguette invece che dentro i caroselli.
                    if (onTitle && dir === 'down' && tabNav && isVisible(tabNav) &&
                        !(cur.closest && cur.closest('.slider-row')) &&
                        cur.closest && cur.closest('.title-container, .info-wrap, .info, .video-actions, .buttons')) {
                        var activeTab = tabNav.querySelector('.nav-item.active') || tabList[0];
                        var episodesTab = tabNav.querySelector('.nav-item.episodes');
                        if (episodesTab && isVisible(episodesTab) &&
                            episodesTab.getBoundingClientRect().width > 10) {
                            var focusFirstEpisode = function () {
                                var first = document.querySelector('.episodes-tab .slider-item a[href*="/titles/"]');
                                if (first && isVisible(first)) { focusEl(first); return true; }
                                return false;
                            };
                            if (!episodesTab.classList.contains('active')) {
                                try { episodesTab.click(); } catch (e) {}
                                setTimeout(function () {
                                    if (focusFirstEpisode()) return;
                                    var fresh = document.querySelector('.tab-nav .nav-item.episodes');
                                    if (fresh) {
                                        fresh.setAttribute('tabindex', '0');
                                        try { fresh.focus(); } catch (e) {}
                                    }
                                }, 240);
                                return true;
                            }
                            if (focusFirstEpisode()) return true;
                            activeTab = episodesTab;
                        }
                        if (activeTab) { focusEl(activeTab); return true; }
                    }

                    // Dai contenuti del titolo (episodi, panoramica, ecc.) Giù
                    // porta prima alla barra delle linguette, non ai correlati.
                    if (onTitle && dir === 'down' && tabNav && isVisible(tabNav) && !tabOwner && cur.closest) {
                        var pane = cur.closest('.episodes-tab, .overview-tab, .details-tab, .trailers-tab, .related-tab');
                        if (pane && pane.getBoundingClientRect().bottom <= tabNav.getBoundingClientRect().top + 8) {
                            var curRect = cur.getBoundingClientRect();
                            var panePool = candidates();
                            var hasBelow = false;
                            for (var ib = 0; ib < panePool.length; ib++) {
                                var eb = panePool[ib];
                                if (eb === cur || !pane.contains(eb)) continue;
                                if (eb.getBoundingClientRect().top >= curRect.bottom + 4) { hasBelow = true; break; }
                            }
                            if (!hasBelow) {
                                var atab = tabNav.querySelector('.nav-item.active') || tabList[0];
                                if (atab) { focusEl(atab); return true; }
                            }
                        }
                    }

                    // Da sotto la barra linguette (es. Correlati) Su torna alla
                    // linguetta attiva, non a quella più vicina a caso.
                    if (onTitle && dir === 'up' && tabNav && isVisible(tabNav) && !tabOwner && cur.closest) {
                        var crUp = cur.getBoundingClientRect();
                        var trUp = tabNav.getBoundingClientRect();
                        if (crUp.top >= trUp.bottom - 6) {
                            var atUp = tabNav.querySelector('.nav-item.active');
                            if (atUp && isVisible(atUp)) { focusEl(atUp); return true; }
                        }
                    }

                    // Dagli episodi, Su porta al selettore stagioni anche se è
                    // allineato a destra (altrimenti salterebbe al logo).
                    var epCard = cur.closest && cur.closest('.episodes-tab .slider-item');
                    if (epCard && dir === 'up') {
                        var stUp = document.querySelector('.episodes-tab .season-trigger');
                        if (stUp && isVisible(stUp)) { focusEl(stUp); return true; }
                    }

                    var c0 = centerOf(cur);
                    var best = null;
                    var bestScore = Infinity;
                    var list = candidates();
                    for (var i = 0; i < list.length; i++) {
                        var el = list[i];
                        if (el === cur || cur.contains(el)) continue;
                        var c = centerOf(el);
                        var dx = c.x - c0.x;
                        var dy = c.y - c0.y;
                        var score = Infinity;
                        if (dir === 'right') {
                            if (dx < 20) continue;
                            score = dx + Math.abs(dy) * (vOverlap(c0.r, c.r) ? 0.45 : 2.6);
                        } else if (dir === 'left') {
                            if (dx > -20) continue;
                            score = -dx + Math.abs(dy) * (vOverlap(c0.r, c.r) ? 0.45 : 2.6);
                        } else if (dir === 'down') {
                            if (dy < 6) continue;
                            score = dy + Math.abs(dx) * (hOverlap(c0.r, c.r) ? 0.5 : 2.2);
                        } else if (dir === 'up') {
                            if (dy > -6) continue;
                            score = -dy + Math.abs(dx) * (hOverlap(c0.r, c.r) ? 0.5 : 2.2);
                        }
                        if (score < bestScore) {
                            bestScore = score;
                            best = el;
                        }
                    }
                    if (best) { focusEl(best); return true; }

                    // Home: se non c'e' piu' nulla sopra nella vista corrente
                    // (dopo essere scesi in basso), riporta la pagina in cima
                    // e rimette il fuoco sul selettore "Generi". Senza questo
                    // il pulsante non era piu' raggiungibile col telecomando.
                    if (dir === 'up' && isHomeListing() && !sidebarOpen() && !modalOpen()) {
                        if (window.scrollY > 2) {
                            window.scrollTo(0, 0);
                            setTimeout(function () {
                                var gtTop = document.querySelector('.genre-trigger');
                                if (gtTop && isVisible(gtTop)) { focusEl(gtTop); return; }
                                var firstTop = document.querySelector('.slider-row .slider-item a, a.play');
                                if (firstTop && isVisible(firstTop)) focusEl(firstTop);
                            }, 70);
                            return true;
                        }
                        var gtNow = document.querySelector('.genre-trigger');
                        if (gtNow && gtNow !== cur && isVisible(gtNow)) { focusEl(gtNow); return true; }
                    }

                    return false;
                }

                function perPage(content, items) {
                    if (!content || !items.length) return 4;
                    var base = items[0].offsetLeft;
                    var count = 0;
                    for (var i = 0; i < items.length; i++) {
                        var it = items[i];
                        if ((it.offsetLeft - base + it.offsetWidth) <= content.clientWidth + 8) count++;
                        else break;
                    }
                    return Math.max(1, count || 4);
                }

                window.__cfReveal = function (card) {
                    // Il banner in cima deve restare intero: quando il fuoco
                    // torna su "Riproduci"/"Altre info" riporta la pagina in
                    // cima, altrimenti la barra taglia logo e trailer.
                    try {
                        if (card && card.closest && card.closest('.billboard, .background-wrap')) {
                            window.scrollTo(0, 0);
                            return;
                        }
                    } catch (e) {}

                    // Elenchi infiniti: quando ci si avvicina al fondo, scrolla
                    // un po' per far caricare al sito altre righe/film.
                    try {
                        var pth = location.pathname;
                        var listing = pth === '/' || /^\/(it|en|es|fr|de)\/(movies|tv-shows|archive|search|anime)/.test(pth);
                        if (listing) {
                            var remain = document.documentElement.scrollHeight - (window.scrollY + window.innerHeight);
                            var nowT = Date.now();
                            if (remain >= 0 && remain < 900 && nowT - (window.__cfLoadAt || 0) > 800) {
                                window.__cfLoadAt = nowT;
                                window.scrollBy(0, 140);
                            }
                        }
                    } catch (e) {}

                    // Solo scorrimento verticale: lo scorrimento orizzontale
                    // dei caroselli e' gestito dalle frecce del sito. Non
                    // forzare transform sul .slider-content, altrimenti si
                    // sovrascrive la paginazione Vue (card fuori posto/doppioni).
                    try {
                        if (!card || !card.getBoundingClientRect) return;
                        var r = card.getBoundingClientRect();
                        var topLimit = 96;
                        var botLimit = window.innerHeight - 56;
                        if (r.top < topLimit) {
                            window.scrollBy(0, r.top - topLimit - 8);
                        } else if (r.bottom > botLimit) {
                            window.scrollBy(0, Math.min(r.bottom - botLimit + 8, 220));
                        }
                    } catch (e) {}
                };

                // ------------------------------------------------------------
                // Categorie della home: la pagina resta identica al sito, ma
                // ogni riga di genere carica TUTTI i titoli del genere man
                // mano che si scorre in orizzontale (60 alla volta).
                // ------------------------------------------------------------
                function localeCode() {
                    var m = location.pathname.match(/^\/(it|en|es|fr|de)(\/|$)/);
                    return m ? m[1] : 'it';
                }

                function homeProps() {
                    try {
                        // window.history: la funzione history() dello storico
                        // di visione piu' sotto oscura il global history.
                        var hs = window.history && window.history.state;
                        return (hs && hs.props) || null;
                    } catch (e) { return null; }
                }

                function genreMap() {
                    var props = homeProps();
                    if (!props || !props.genres) return null;
                    var map = {};
                    for (var i = 0; i < props.genres.length; i++) {
                        var g = props.genres[i];
                        if (!g || g.id == null) continue;
                        if (g.name) map[String(g.name).trim().toLowerCase()] = g;
                        var tr = g.translations || [];
                        for (var j = 0; j < tr.length; j++) {
                            if (tr[j] && tr[j].key === 'name' && tr[j].value) {
                                map[String(tr[j].value).trim().toLowerCase()] = g;
                            }
                        }
                    }
                    return map;
                }

                function rowGenre(row) {
                    if (!row) return null;
                    if (row.__cfGenre) return row.__cfGenre;
                    var map = genreMap();
                    if (!map) return null;
                    var link = row.querySelector('.row-header a[href*="browse/genre"]');
                    var name = '';
                    if (link) {
                        var m = String(link.getAttribute('href') || '').match(/[?&]g=([^&]+)/);
                        if (m) name = decodeURIComponent(m[1].replace(/\+/g, ' '));
                    }
                    if (!name) {
                        var label = row.querySelector('.row-header .label');
                        if (label) name = label.textContent || '';
                    }
                    var g = map[String(name).trim().toLowerCase()];
                    if (g) row.__cfGenre = g;
                    return g || null;
                }

                // Percorso "Sfoglia tutti" di una riga non-genere
                // (trending, latest, top10, upcoming...).
                function rowBrowsePath(row) {
                    if (!row) return null;
                    var link = row.querySelector('.row-header a[href*="browse/"]');
                    if (!link) return null;
                    var href = String(link.getAttribute('href') || '');
                    if (href.indexOf('browse/genre') !== -1) return null;
                    var m = href.match(/\/(it|en|es|fr|de)\/browse\/([a-z0-9\-]+)/i);
                    if (!m) return null;
                    return '/' + m[1] + '/browse/' + m[2];
                }

                function genreCardProps(props, t) {
                    var imgs = t.images || [];
                    var im = null;
                    for (var i = 0; i < imgs.length; i++) { if (imgs[i].type === 'cover') { im = imgs[i]; break; } }
                    if (!im) for (var j = 0; j < imgs.length; j++) { if (imgs[j].type === 'poster') { im = imgs[j]; break; } }
                    if (!im) im = imgs[0];
                    var hp = homeProps();
                    var cdn = (props && props.cdn_url) || (hp && hp.cdn_url) || ('https://cdn.' + location.hostname);
                    return {
                        href: '/' + localeCode() + '/titles/' + t.id + '-' + t.slug,
                        name: t.name || '',
                        src: im ? (cdn.replace(/\/+$/, '') + '/images/' + im.filename) : ''
                    };
                }

                function appendGenreCards(row, content, props, titles) {
                    var seen = {};
                    qsa('.slider-item a', content).forEach(function (a) {
                        seen[a.getAttribute('href')] = true;
                    });
                    var template = content.querySelector('.slider-item');
                    var frag = document.createDocumentFragment();
                    var count = 0;
                    for (var i = 0; i < titles.length; i++) {
                        var t = titles[i];
                        if (!t || t.id == null) continue;
                        var info = genreCardProps(props, t);
                        if (!info.src || seen[info.href]) continue;
                        seen[info.href] = true;

                        var item;
                        if (template) {
                            item = template.cloneNode(true);
                        } else {
                            item = document.createElement('div');
                            item.className = 'slider-item';
                            var a0 = document.createElement('a');
                            var box0 = document.createElement('div');
                            box0.className = 'box-16x9';
                            var img0 = document.createElement('img');
                            img0.className = 'cover-image';
                            box0.appendChild(img0);
                            a0.appendChild(box0);
                            item.appendChild(a0);
                        }
                        var a = item.querySelector('a');
                        if (!a) continue;
                        a.setAttribute('href', info.href);
                        a.setAttribute('tabindex', '0');
                        a.setAttribute('aria-label', info.name);
                        a.setAttribute('title', info.name);
                        qsa('.cf-badge-seen, .cf-badge-progress, .cf-card-bar', item).forEach(function (b) {
                            if (b.parentNode) b.parentNode.removeChild(b);
                        });
                        var img = item.querySelector('img.cover-image') || item.querySelector('img');
                        if (img) {
                            img.removeAttribute('srcset');
                            img.removeAttribute('sizes');
                            img.setAttribute('loading', 'lazy');
                            img.setAttribute('src', info.src);
                            img.setAttribute('alt', info.name);
                        }
                        frag.appendChild(item);
                        count++;
                    }
                    content.appendChild(frag);
                    return count;
                }

                function loadRowMore(row, cb) {
                    if (!row) { if (cb) cb(false); return; }
                    if (cb) (row.__cfRowWaiters = row.__cfRowWaiters || []).push(cb);
                    if (row.__cfRowDone) { flushRowWaiters(row, false); return; }
                    if (row.__cfRowLoading) return;
                    var g = rowGenre(row);
                    var browse = g ? null : rowBrowsePath(row);
                    var content = row.querySelector('.slider-content');
                    if ((!g && !browse) || !content) { row.__cfRowDone = true; flushRowWaiters(row, false); return; }
                    if (row.__cfRowShown == null) {
                        row.__cfRowShown = qsa('.slider-item', content).length;
                    }
                    var next = (row.__cfRowPage || 0) + 1;
                    row.__cfRowLoading = true;
                    var url = g
                        ? '/' + localeCode() + '/archive?genre%5B0%5D=' + encodeURIComponent(g.id) + '&page=' + next
                        : browse + '?page=' + next;
                    fetch(url, {
                        headers: { 'X-Requested-With': 'XMLHttpRequest' },
                        credentials: 'include'
                    }).then(function (r) {
                        return r.text();
                    }).then(function (html) {
                        var doc = new DOMParser().parseFromString(html, 'text/html');
                        var holder = doc.querySelector('[data-page]');
                        var data = null;
                        if (holder) { try { data = JSON.parse(holder.getAttribute('data-page')); } catch (e) {} }
                        var props = data && data.props ? data.props : null;
                        if (!props || !props.titles || !props.titles.length) {
                            row.__cfRowDone = true;
                            return;
                        }
                        row.__cfRowPage = next;
                        var added = appendGenreCards(row, content, props, props.titles);
                        row.__cfRowShown = (row.__cfRowShown || 0) + added;
                        if (!added) {
                            row.__cfRowDone = true;
                        } else if (props.totalCount && row.__cfRowShown >= props.totalCount) {
                            row.__cfRowDone = true;
                        }
                    }).catch(function () {
                        // Riprova al prossimo tentativo.
                    }).then(function () {
                        row.__cfRowLoading = false;
                        flushRowWaiters(row, true);
                    });
                }

                function flushRowWaiters(row, ok) {
                    var ws = row.__cfRowWaiters || [];
                    row.__cfRowWaiters = [];
                    for (var i = 0; i < ws.length; i++) {
                        try { ws[i](ok); } catch (e) {}
                    }
                }

                function history() {
                    var now = Date.now();
                    if (histCache && histAt && now - histAt < 15000) return histCache;
                    histCache = [];
                    histMap = {};
                    try {
                        if (window.CFAndroid && CFAndroid.getWatchHistory) {
                            histCache = JSON.parse(CFAndroid.getWatchHistory() || '[]') || [];
                        }
                    } catch (e) { histCache = []; }
                    for (var i = 0; i < histCache.length; i++) {
                        var r = histCache[i];
                        if (r && r.id != null) histMap[String(r.id)] = r;
                    }
                    histAt = now;
                    return histCache;
                }

                function findRec(id) {
                    history();
                    var sId = String(id);
                    var best = histMap[sId] || null;
                    var prefix = sId + ':';
                    for (var i = 0; i < histCache.length; i++) {
                        var r = histCache[i];
                        if (!r || r.id == null) continue;
                        if (String(r.id).indexOf(prefix) !== 0) continue;
                        if (!best || (Number(r.updated) || 0) > (Number(best.updated) || 0)) best = r;
                    }
                    return best;
                }

                function findEpisodeRec(titleId, epId) {
                    history();
                    if (epId) return histMap[String(titleId) + ':' + String(epId)] || null;
                    return null;
                }

                function findEpisodeRecByName(titleId, season, number) {
                    history();
                    var want = 'S' + season + ':E' + number;
                    var prefix = String(titleId) + ':';
                    for (var i = 0; i < histCache.length; i++) {
                        var r = histCache[i];
                        if (!r || r.id == null) continue;
                        var sid = String(r.id);
                        if (sid !== String(titleId) && sid.indexOf(prefix) !== 0) continue;
                        var nm = String(r.name || '').toUpperCase().replace(/\s+/g, '');
                        if (nm.indexOf(want.toUpperCase()) !== -1) return r;
                    }
                    return null;
                }

                var epIdCache = {};
                var epIdAt = 0;
                var epIdRoute = '';

                function titleSeasonsFromVue() {
                    try {
                        var root = document.querySelector('#app');
                        var vnode = root && (root._vnode || (root.__vue_app__ && root.__vue_app__._vnode));
                        if (!vnode) return null;
                        var stack = [vnode];
                        var seen = new Set();
                        var guard = 0;
                        while (stack.length && guard < 6000) {
                            guard++;
                            var v = stack.pop();
                            if (!v || seen.has(v)) continue;
                            seen.add(v);
                            var p = v.props;
                            if (p) {
                                var cand = p.title || p.show || p.data;
                                if (cand && Array.isArray(cand.seasons)) return cand.seasons;
                                if (Array.isArray(p.seasons)) return p.seasons;
                                if (Array.isArray(p.episodes)) return [{ number: 1, episodes: p.episodes }];
                            }
                            if (v.component && v.component.subTree) stack.push(v.component.subTree);
                            if (v.subTree) stack.push(v.subTree);
                            if (Array.isArray(v.children)) {
                                for (var ci = 0; ci < v.children.length; ci++) stack.push(v.children[ci]);
                            }
                        }
                    } catch (e) {}
                    return null;
                }

                function episodeIdFor(season, number) {
                    if (!number) return null;
                    var routeKey = location.pathname + location.search;
                    var now = Date.now();
                    if (epIdRoute !== routeKey || now - epIdAt > 8000) {
                        epIdCache = {};
                        epIdRoute = routeKey;
                        epIdAt = now;
                        var seasons = titleSeasonsFromVue();
                        if (seasons) {
                            for (var i = 0; i < seasons.length; i++) {
                                var sn = Number(seasons[i].number || (i + 1));
                                var eps = seasons[i].episodes || [];
                                for (var j = 0; j < eps.length; j++) {
                                    var e = eps[j];
                                    if (e && e.id != null && e.number != null) {
                                        epIdCache[sn + ':' + Number(e.number)] = String(e.id);
                                    }
                                }
                            }
                        }
                    }
                    return epIdCache[season + ':' + number] || null;
                }

                function currentSeasonNumber() {
                    var t = document.querySelector('.episodes-tab .season-trigger');
                    var m = t && String(t.textContent || '').match(/(\d+)/);
                    return m ? parseInt(m[1], 10) : 1;
                }

                function pctOf(rec) {
                    var dur = rec && rec.duration ? Number(rec.duration) : 0;
                    var min = rec && rec.minutes ? Number(rec.minutes) : 0;
                    if (!dur || !min) return 0;
                    return Math.max(0, Math.min(100, Math.round(min / dur * 100)));
                }

                function renderCards() {
                    qsa('.slider-item').forEach(function (item) {
                        var a = item.querySelector('a[href*="/titles/"]');
                        if (!a) return;
                        var m = (a.getAttribute('href') || '').match(/\/titles\/(\d+)/);
                        if (!m) return;
                        var rec;
                        var epTab = item.closest && item.closest('.episodes-tab');
                        if (epTab) {
                            var season = currentSeasonNumber();
                            var numEl = item.querySelector('.number');
                            var epNum = numEl ? parseInt(String(numEl.textContent || '').replace(/\D+/g, ''), 10) : 0;
                            if (!epNum) epNum = qsa('.slider-item', epTab).indexOf(item) + 1;
                            var epId = episodeIdFor(season, epNum);
                            rec = findEpisodeRec(m[1], epId) || findEpisodeRecByName(m[1], season, epNum);
                        } else {
                            rec = findRec(m[1]);
                        }
                        var box = item.querySelector('.box-16x9');
                        if (!box) return;
                        var bar = box.querySelector('.cf-card-bar');
                        var badge = box.querySelector('.cf-badge-seen, .cf-badge-progress');
                        if (!rec || !rec.minutes || !rec.duration) {
                            if (bar) bar.remove();
                            if (badge) badge.remove();
                            return;
                        }
                        var pct = pctOf(rec);
                        box.style.position = 'relative';
                        if (!bar) {
                            bar = document.createElement('div');
                            bar.className = 'cf-card-bar';
                            bar.innerHTML = '<span></span>';
                            box.appendChild(bar);
                        }
                        var inner = bar.querySelector('span');
                        if (inner) inner.style.width = Math.max(2, Math.min(100, pct)) + '%';
                        if (pct >= 90) {
                            if (!badge || !badge.classList.contains('cf-badge-seen')) {
                                if (badge) badge.remove();
                                badge = document.createElement('div');
                                badge.className = 'cf-badge-seen';
                                badge.textContent = 'Visto';
                                box.appendChild(badge);
                            }
                        } else if (badge && badge.classList.contains('cf-badge-seen')) {
                            badge.remove();
                        }
                    });
                }

                function titleCleanup() {
                    var btn = document.getElementById('cf-resume-play');
                    if (btn) btn.remove();
                    var st = document.getElementById('cf-resume-status');
                    if (st) st.remove();
                    qsa('a.play').forEach(function (p) {
                        p.style.removeProperty('display');
                        p.classList.remove('cf-resume-btn');
                    });
                }

                function renderTitle() {
                    if (location.pathname.indexOf('/titles/') === -1) {
                        titleCleanup();
                        return;
                    }
                    var titleId = (location.pathname.match(/\/titles\/(\d+)/) || [])[1];
                    if (!titleId) return;
                    var rec = findRec(titleId);
                    var play = document.querySelector('.video-actions a.play:not(#cf-resume-play)') ||
                        document.querySelector('a.play:not(#cf-resume-play)') ||
                        document.querySelector('a.tc-play');
                    if (!play) return;
                    if (!rec || !rec.minutes || !rec.duration) {
                        titleCleanup();
                        return;
                    }

                    var pct = pctOf(rec);
                    var seen = pct >= 90;
                    var remaining = Math.max(0, 100 - pct);
                    var duration = Number(rec.duration) || 0;
                    var actions = play.closest('.video-actions') || play.parentNode;
                    var buttons = document.querySelector('.overview-tab .buttons') || actions.parentNode;
                    var status = document.getElementById('cf-resume-status');

                    if (seen) {
                        var oldBtn = document.getElementById('cf-resume-play');
                        if (oldBtn) oldBtn.remove();
                        play.style.removeProperty('display');
                        play.classList.remove('cf-resume-btn');
                        if (!status) {
                            status = document.createElement('div');
                            status.id = 'cf-resume-status';
                            status.className = 'cf-watch-status';
                            if (buttons && buttons.parentNode) buttons.parentNode.insertBefore(status, buttons.nextSibling);
                        }
                        status.innerHTML = '<span class="cf-seen-pill">Già visto</span><span>Titolo completato (100%)</span>';
                        return;
                    }

                    play.style.setProperty('display', 'none', 'important');

                    var href = play.getAttribute('href') || '';
                    if (href) {
                        var sep = href.indexOf('?') === -1 ? '?' : '&';
                        if (rec.ep && href.indexOf('episode_id=') === -1) {
                            href += sep + 'episode_id=' + rec.ep;
                            sep = '&';
                        }
                        if (href.indexOf('resume=') === -1) href += sep + 'resume=' + rec.minutes;
                    }

                    var btn = document.getElementById('cf-resume-play');
                    if (!btn) {
                        btn = document.createElement('a');
                        btn.id = 'cf-resume-play';
                        btn.className = 'play cf-resume-btn';
                        btn.innerHTML = '<svg viewBox="0 0 384 512" width="0.9em" height="1.2em" class="play-icon"><path fill="currentColor" d="M73 39c-14.8-9.1-33.4-9.4-48.5-.9S0 62.6 0 80v352c0 17.4 9.4 33.4 24.5 41.9S58.2 482 73 473l288-176c14.3-8.7 23-24.2 23-41s-8.7-32.2-23-41z"></path></svg><span></span>';
                        if (actions && actions.parentNode) actions.insertBefore(btn, play);
                    }
                    if (href) btn.setAttribute('href', href);
                    var label = btn.querySelector('span');
                    var epTag = '';
                    try {
                        var s = (rec.name || '').toString();
                        var m = s.match(/S\d+\s*:\s*E\d+|Stagione\s*\d+[^\n]*Episodio\s*\d+/i);
                        if (m) epTag = ' ' + m[0];
                    } catch (e) {}
                    if (label) label.textContent = 'Riprendi' + epTag + ' (' + rec.minutes + ' min)';

                    if (!status) {
                        status = document.createElement('div');
                        status.id = 'cf-resume-status';
                        status.className = 'cf-watch-status';
                        if (buttons && buttons.parentNode) buttons.parentNode.insertBefore(status, buttons.nextSibling);
                    }
                    var restTxt = duration > 0
                        ? 'Ti restano ' + Math.max(0, duration - rec.minutes) + ' min'
                        : 'Riprendi da dove eri rimasto';
                    status.innerHTML =
                        '<span>Visto: <b>' + rec.minutes + ' min</b> (' + pct + '%)</span>' +
                        '<span class="cf-watch-sep">|</span>' +
                        '<span><b>' + remaining + '%</b> da vedere</span>' +
                        '<span class="cf-watch-sep">|</span>' +
                        '<span>' + restTxt + '</span>' +
                        '<span class="cf-watch-bar"><span style="width:' + pct + '%"></span></span>';
                }

                function focusPlayer() {
                    var outer = document.querySelector('iframe');
                    if (!outer) return false;
                    var target = outer;
                    try {
                        var d = outer.contentDocument;
                        var inner = d && d.querySelector('iframe');
                        if (inner) target = inner;
                    } catch (e) {}
                    try { target.setAttribute('tabindex', '0'); } catch (e) {}
                    try { target.focus(); } catch (e) {}
                    try { window.scrollTo(0, 0); } catch (e) {}
                    return true;
                }
                window.__cfFocusPlayer = focusPlayer;

                function retry(fn, tries, delay) {
                    var n = 0;
                    (function tick() {
                        n++;
                        var done = false;
                        try { done = fn(n); } catch (e) {}
                        if (done || n >= tries) return;
                        setTimeout(tick, delay);
                    })();
                }

                // ------------------------------------------------------------
                // Banner (billboard): anteprima video, play/riavvio e audio.
                // Il sito avvia da solo un'anteprima vixcloud e la rimuove
                // dopo 60s; con il telecomando non si poteva ne' riavviare
                // ne' attivare l'audio. Questi comandi restano agganciati
                // al billboard visibile, cosi' funzionano anche se il sito
                // trasforma il banner in un carosello di piu' film.
                // ------------------------------------------------------------
                window.__cfHeroSrc = window.__cfHeroSrc || {};

                var HERO_ICON_SOUND_OFF = 'M301.1 34.8C312.6 40 320 51.4 320 64v384c0 12.6-7.4 24-18.9 29.2s-25 3.1-34.4-5.3L131.8 352H64c-35.3 0-64-28.7-64-64v-64c0-35.3 28.7-64 64-64h67.8L266.7 40.1c9.4-8.4 22.9-10.4 34.4-5.3M425 167l55 55l55-55c9.4-9.4 24.6-9.4 33.9 0s9.4 24.6 0 33.9l-55 55l55 55c9.4 9.4 9.4 24.6 0 33.9s-24.6 9.4-33.9 0l-55-55l-55 55c-9.4 9.4-24.6 9.4-33.9 0s-9.4-24.6 0-33.9l55-55l-55-55c-9.4-9.4-9.4-24.6 0-33.9s24.6-9.4 33.9 0';
                var HERO_ICON_SOUND_ON = 'M533.6 32.5C598.5 85.2 640 165.8 640 256s-41.5 170.7-106.4 223.5c-10.3 8.4-25.4 6.8-33.8-3.5s-6.8-25.4 3.5-33.8c54.2-44 88.7-111 88.7-186.2s-34.5-142.2-88.7-186.3c-10.3-8.4-11.8-23.5-3.5-33.8s23.5-11.8 33.8-3.5zM473.1 107c43.2 35.2 70.9 88.9 70.9 149s-27.7 113.8-70.9 149c-10.3 8.4-25.4 6.8-33.8-3.5s-6.8-25.4 3.5-33.8C475.3 341.3 496 301.1 496 256s-20.7-85.3-53.2-111.8c-10.3-8.4-11.8-23.5-3.5-33.8s23.5-11.8 33.8-3.5zM405.1 172.6c12.3 20.4 19.9 44.1 19.9 69.4c0 25.2-7.6 49-19.9 69.4c-6.5 10.8-20.6 14.3-31.4 7.8s-14.3-20.6-7.8-31.4c8.1-13.5 13.1-29 13.1-45.8s-5-32.3-13.1-45.8c-6.5-10.8-3-24.9 7.8-31.4s24.9-3 31.4 7.8zM365.4 256c0-9.6-2.6-18.6-7.2-26.4c-6.3-10.9-2.5-24.9 8.4-31.2s24.9-2.5 31.2 8.4c8.6 14.7 13.6 31.6 13.6 49.2s-5 34.5-13.6 49.2c-6.3 10.9-20.3 14.7-31.2 8.4s-14.7-20.3-8.4-31.2c4.6-7.8 7.2-16.8 7.2-26.4z';
                var HERO_ICON_PLAY = 'M73 39c-14.8-9.1-33.4-9.4-48.5-.9S0 62.6 0 80v352c0 17.4 9.4 33.4 24.5 41.9S58.2 482 73 473l288-176c14.3-8.7 23-24.2 23-41s-8.7-32.2-23-41z';

                function heroBillboards() {
                    return qsa('.billboard').filter(function (b) {
                        var r = b.getBoundingClientRect();
                        return r.width > 120 && r.height > 60;
                    });
                }

                function activeBillboard() {
                    var list = heroBillboards();
                    if (!list.length) return null;
                    var vh = window.innerHeight;
                    var best = null;
                    var bestScore = Infinity;
                    for (var i = 0; i < list.length; i++) {
                        var r = list[i].getBoundingClientRect();
                        if (r.bottom < -10 || r.top > vh) continue;
                        var score = Math.abs(r.top - 92) + Math.abs(r.left) * 0.5;
                        if (score < bestScore) { bestScore = score; best = list[i]; }
                    }
                    return best || list[0];
                }

                // Il billboard e il suo sfondo sono due fratelli dentro lo
                // stesso contenitore (il video non e' dentro .billboard).
                function billboardWrap(bill) {
                    if (!bill) return null;
                    var p = bill.parentElement;
                    if (p) {
                        var bws = Array.prototype.filter.call(p.children, function (c) {
                            return c.classList && c.classList.contains('background-wrap');
                        });
                        var bills = Array.prototype.filter.call(p.children, function (c) {
                            return c.classList && c.classList.contains('billboard');
                        });
                        var bi = bills.indexOf(bill);
                        if (bws.length && bi >= 0 && bws[bi]) return bws[bi];
                        var prev = bill.previousElementSibling;
                        while (prev) {
                            if (prev.classList && prev.classList.contains('background-wrap')) return prev;
                            prev = prev.previousElementSibling;
                        }
                    }
                    var all = qsa('.background-wrap');
                    var br = bill.getBoundingClientRect();
                    var best = null;
                    var bestD = Infinity;
                    for (var k = 0; k < all.length; k++) {
                        var r = all[k].getBoundingClientRect();
                        if (r.width < 100) continue;
                        var d = Math.abs((r.left + r.width / 2) - (br.left + br.width / 2)) +
                            Math.abs(r.top - br.top) * 2;
                        if (d < bestD) { bestD = d; best = all[k]; }
                    }
                    return best;
                }

                function billboardKey(bill) {
                    if (!bill) return '';
                    var a = bill.querySelector('.info-buttons a.play[href], .info-buttons a[href], .info-button.play[href]');
                    if (a && a.getAttribute('href')) return a.getAttribute('href');
                    var img = bill.querySelector('.title img');
                    if (img) return img.getAttribute('alt') || img.getAttribute('src') || '';
                    var bg = billboardWrap(bill) && billboardWrap(bill).querySelector('.background-image');
                    var style = bg ? (bg.getAttribute('style') || '') : '';
                    return style;
                }

                function heroPreviewSrc(bill) {
                    var wrap = billboardWrap(bill);
                    if (!wrap) return '';
                    var key = billboardKey(bill);
                    var ifr = wrap.querySelector('.trailer-preview iframe');
                    if (ifr) {
                        var src = ifr.getAttribute('src') || '';
                        if (src && src !== 'about:blank') {
                            if (key) window.__cfHeroSrc[key] = src;
                            return src;
                        }
                    }
                    var tp = wrap.querySelector('.trailer-preview');
                    var lazy = tp && (tp.getAttribute('data-src') || tp.getAttribute('data-embed'));
                    if (lazy) return lazy;
                    return (key && window.__cfHeroSrc[key]) || '';
                }

                function heroPreviewIframe(bill) {
                    var wrap = billboardWrap(bill);
                    if (!wrap) return null;
                    var tp = wrap.querySelector('.trailer-preview');
                    if (!tp || !isVisible(tp)) return null;
                    var ifr = tp.querySelector('iframe');
                    if (!ifr) return null;
                    var src = ifr.getAttribute('src') || '';
                    if (!src || src === 'about:blank') return null;
                    return ifr;
                }

                function setHeroMuteIcon(btn, muted) {
                    if (!btn) return;
                    btn.setAttribute('data-muted', muted ? '1' : '0');
                    btn.setAttribute('aria-label', muted ? 'Attiva audio' : 'Disattiva audio');
                    var vb = muted ? '0 0 576 512' : '0 0 640 512';
                    var wd = muted ? '1.36em' : '1.5em';
                    var d = muted ? HERO_ICON_SOUND_OFF : HERO_ICON_SOUND_ON;
                    btn.innerHTML = '<svg data-v-39933723="" viewBox="' + vb + '" width="' + wd +
                        '" height="1.2em"><path fill="currentColor" d="' + d + '"></path></svg>';
                }

                function makeHeroMute() {
                    var b = document.createElement('div');
                    b.className = 'mute-button cf-hero-mute';
                    b.setAttribute('data-v-39933723', '');
                    b.setAttribute('tabindex', '0');
                    b.setAttribute('role', 'button');
                    b.setAttribute('data-cf-click', '1');
                    b.setAttribute('data-muted', '1');
                    setHeroMuteIcon(b, true);
                    b.addEventListener('click', function (ev) {
                        ev.preventDefault();
                        ev.stopPropagation();
                        toggleHeroMute(b);
                    });
                    return b;
                }

                function makeHeroPlay() {
                    var b = document.createElement('div');
                    b.className = 'mute-button cf-hero-play';
                    b.setAttribute('data-v-39933723', '');
                    b.setAttribute('tabindex', '0');
                    b.setAttribute('role', 'button');
                    b.setAttribute('data-cf-click', '1');
                    b.setAttribute('aria-label', 'Avvia anteprima');
                    b.innerHTML = '<svg data-v-39933723="" viewBox="0 0 384 512" width="1.2em" height="1.2em">' +
                        '<path fill="currentColor" d="' + HERO_ICON_PLAY + '"></path></svg>';
                    return b;
                }

                function toggleHeroMute(btn) {
                    var bill = activeBillboard();
                    var ifr = heroPreviewIframe(bill);
                    if (!ifr) return false;
                    var muted = btn.getAttribute('data-muted') !== '0';
                    try {
                        ifr.contentWindow.postMessage('CF_HERO_AUDIO:' + (muted ? 'unmute' : 'mute'), '*');
                    } catch (e) { return false; }
                    setHeroMuteIcon(btn, !muted);
                    return true;
                }

                function ensureHeroPreview(bill, src) {
                    var wrap = billboardWrap(bill);
                    if (!wrap || !src) return null;
                    var tp = wrap.querySelector('.trailer-preview');
                    if (tp) {
                        // Riusa il contenitore del sito (anche se vuoto):
                        // evita due video sovrapposti che suonerebbero
                        // entrambi quando il sito ricrea la sua anteprima.
                        var ifr = tp.querySelector('iframe');
                        if (!ifr) {
                            ifr = document.createElement('iframe');
                            ifr.setAttribute('data-v-39933723', '');
                            ifr.setAttribute('frameborder', '0');
                            ifr.setAttribute('width', '100%');
                            ifr.setAttribute('height', '100%');
                            ifr.setAttribute('allow', 'autoplay; fullscreen');
                            tp.appendChild(ifr);
                        }
                        var cur = ifr.getAttribute('src') || '';
                        if (!cur || cur === 'about:blank') ifr.setAttribute('src', src);
                        tp.classList.add('cf-trailer-preview');
                        tp.style.display = 'block';
                        tp.style.visibility = 'visible';
                        tp.style.opacity = '1';
                        if (!tp.querySelector('.mute-button')) tp.appendChild(makeHeroMute());
                        return tp;
                    }
                    // Il sito aveva rimosso l'anteprima: la ricreiamo con
                    // la stessa struttura/CSS del banner.
                    tp = document.createElement('div');
                    tp.className = 'trailer-preview cf-trailer-preview';
                    tp.setAttribute('data-v-39933723', '');
                    tp.setAttribute('data-v-5711738b', '');
                    tp.style.opacity = '1';
                    var frame = document.createElement('iframe');
                    frame.setAttribute('data-v-39933723', '');
                    frame.setAttribute('frameborder', '0');
                    frame.setAttribute('width', '100%');
                    frame.setAttribute('height', '100%');
                    frame.setAttribute('allow', 'autoplay; fullscreen');
                    frame.setAttribute('src', src);
                    tp.appendChild(frame);
                    tp.appendChild(makeHeroMute());
                    var shadow = wrap.querySelector('.top-shadow');
                    wrap.insertBefore(tp, shadow || null);
                    return tp;
                }

                function startHeroPreview(bill) {
                    bill = bill || activeBillboard();
                    if (!bill) return false;
                    var src = heroPreviewSrc(bill);
                    if (!src) return false;
                    ensureHeroPreview(bill, src);
                    window.__cfHeroJustStarted = Date.now();
                    // Se il sito rimuove di nuovo l'anteprima subito dopo,
                    // ricreala e porta il fuoco sul pulsante audio. Prova
                    // piu' volte: il player/iframe puo' impiegare un attimo
                    // e il primo tentativo a volte cade nel vuoto.
                    var focusHeroMute = function () {
                        var b2 = activeBillboard();
                        var w2 = b2 ? billboardWrap(b2) : null;
                        if (!w2) return;
                        var t2 = w2.querySelector('.trailer-preview');
                        if (!t2 || !t2.querySelector('iframe')) ensureHeroPreview(b2, src);
                        var mute = w2.querySelector('.mute-button');
                        if (mute && isVisible(mute)) {
                            try { focusEl(mute); } catch (e) {}
                        }
                    };
                    setTimeout(focusHeroMute, 350);
                    setTimeout(focusHeroMute, 900);
                    setTimeout(focusHeroMute, 1800);
                    return true;
                }

                function syncHeroControls() {
                    if (!isHomeListing()) return;
                    var bills = heroBillboards();
                    for (var i = 0; i < bills.length; i++) {
                        var bill = bills[i];
                        var wrap = billboardWrap(bill);
                        if (!wrap) continue;
                        var key = billboardKey(bill);
                        var tp = wrap.querySelector('.trailer-preview');
                        var ifr = tp && tp.querySelector('iframe');
                        var src = '';
                        if (ifr) {
                            src = ifr.getAttribute('src') || '';
                            if (src && src !== 'about:blank') {
                                if (key) window.__cfHeroSrc[key] = src;
                                tp.classList.add('cf-trailer-preview');
                                var nativeMute = tp.querySelector('.mute-button');
                                if (nativeMute && !nativeMute.classList.contains('cf-hero-mute')) {
                                    nativeMute.setAttribute('tabindex', '0');
                                    nativeMute.setAttribute('role', 'button');
                                    nativeMute.setAttribute('data-cf-click', '1');
                                    nativeMute.setAttribute('data-cf-hero-native', '1');
                                    if (!nativeMute.getAttribute('aria-label')) {
                                        nativeMute.setAttribute('aria-label', 'Audio anteprima');
                                    }
                                }
                            }
                        }
                        if (!wrap.__cfHeroClick) {
                            wrap.__cfHeroClick = true;
                            wrap.addEventListener('click', function (ev) {
                                var t = ev.target;
                                if (!t || (t.closest && t.closest('.mute-button, .cf-hero-play, .trailer-preview'))) return;
                                var bb = activeBillboard();
                                if (!bb || heroPreviewIframe(bb)) return;
                                if (startHeroPreview(bb)) {
                                    ev.preventDefault();
                                    ev.stopPropagation();
                                }
                            }, true);
                        }
                        var play = wrap.querySelector('.cf-hero-play');
                        if (!play) {
                            play = makeHeroPlay();
                            play.addEventListener('click', function (ev) {
                                ev.preventDefault();
                                ev.stopPropagation();
                                startHeroPreview(activeBillboard());
                            });
                            var sh = wrap.querySelector('.top-shadow');
                            wrap.insertBefore(play, sh || null);
                        }
                        // Se il sito trasforma il banner in un carosello,
                        // rende raggiungibili col telecomando le sue frecce
                        // e i pallini di navigazione.
                        qsa('.slide-left, .slide-right, .carousel-arrow, .billboard-arrow, ' +
                            '.billboard-dots .dot, .billboard-dot', bill).forEach(function (c) {
                            if (c.getAttribute('tabindex') !== '0') c.setAttribute('tabindex', '0');
                            if (!c.getAttribute('role')) c.setAttribute('role', 'button');
                            if (c.getAttribute('data-cf-click') !== '1') c.setAttribute('data-cf-click', '1');
                        });
                        var active = !!(ifr && src && src !== 'about:blank' && isVisible(tp));
                        play.style.display = active ? 'none' : 'flex';
                        play.setAttribute('tabindex', active ? '-1' : '0');
                        play.setAttribute('aria-hidden', active ? 'true' : 'false');
                        if (active && (document.activeElement === play ||
                            (document.activeElement === document.body &&
                                Date.now() - (window.__cfHeroJustStarted || 0) < 4000))) {
                            var nm = wrap.querySelector('.mute-button');
                            var infoPlay = bill.querySelector('.info-buttons a.play, .info-button.play');
                            if (nm && isVisible(nm)) focusEl(nm);
                            else if (infoPlay && isVisible(infoPlay)) focusEl(infoPlay);
                        }
                        if (!active) {
                            // La foto e' cliccabile anche col telecomando:
                            // il pulsante play in basso a destra e' il
                            // controllo focalizzabile corrispondente.
                            play.style.pointerEvents = 'auto';
                        }
                    }
                }

                function initialFocus(force) {
                    if (window.__cfInitialPageFocus && !force) return;
                    if (force) window.__cfInitialPageFocus = false;
                    retry(function (n) {
                        if (window.__cfInitialPageFocus) return true;
                        var ae = document.activeElement;
                        if (window.__cfUserMoved ||
                            (ae && ae !== document.body && ae !== document.documentElement)) {
                            window.__cfInitialPageFocus = true;
                            return true;
                        }
                        if (location.pathname.indexOf('/watch') !== -1 || location.pathname.indexOf('/iframe') !== -1) {
                            if (focusPlayer()) {
                                window.__cfInitialPageFocus = true;
                                return true;
                            }
                            return false;
                        }
                        var target = null;
                        if (location.pathname.indexOf('/titles/') !== -1) {
                            target = document.getElementById('cf-resume-play') ||
                                document.querySelector('.video-actions a.play:not(#cf-resume-play)') ||
                                document.querySelector('a.play:not(#cf-resume-play)');
                            if (!target || !isVisible(target)) {
                                var firstEp = document.querySelector('.episodes-tab .slider-item a[href*="/titles/"]');
                                if (firstEp && isVisible(firstEp)) target = firstEp;
                            }
                            if (!target || !isVisible(target)) {
                                var trigStart = document.querySelector('.episodes-tab .season-trigger');
                                if (trigStart && isVisible(trigStart)) target = trigStart;
                            }
                            if (!target || !isVisible(target)) {
                                var activeTabStart = document.querySelector('.tab-nav .nav-item.active');
                                if (activeTabStart && isVisible(activeTabStart)) target = activeTabStart;
                            }
                        } else {
                            // Home/Catalogo: parti dal pulsante del billboard
                            // ("Riproduci"). Cosi' la pagina resta in cima e
                            // il banner con il trailer automatico si vede
                            // tutto, senza essere tagliato dalla barra.
                            var bill = activeBillboard() || document.querySelector('.billboard');
                            if (bill) {
                                var billBtn = bill.querySelector('.info-buttons a.play') ||
                                    bill.querySelector('.info-buttons a');
                                if (billBtn && isVisible(billBtn)) target = billBtn;
                            }
                            if (!target || !isVisible(target)) {
                                var cards = qsa('.slider-item a').filter(isVisible);
                                target = cards.length ? cards[0] : null;
                            }
                        }
                        if (target && isVisible(target)) {
                            focusEl(target);
                            window.__cfInitialPageFocus = true;
                            return true;
                        }
                        // Solo se la pagina non ha proprio contenuti (dopo ~8s)
                        // ripiega su un controllo innocuo della barra in alto.
                        if (n >= 20) {
                            var safe = document.querySelector('.search-bar-item, .navbar-toggler');
                            if (safe && isVisible(safe)) focusEl(safe);
                            window.__cfInitialPageFocus = true;
                            return true;
                        }
                        return false;
                    }, 30, 400);
                }

                function restoreFocus() {
                    var ae = document.activeElement;
                    if (ae && ae !== document.body && ae !== document.documentElement) return;
                    if (modalOpen()) return;
                    var last = window.__cfLastFocus;
                    if (!last || window.__cfLastPath !== location.pathname) return;
                    if (last.href) {
                        var same = document.querySelector('a[href="' + last.href.replace(/"/g, '\\"') + '"]');
                        if (same && isVisible(same)) { focusEl(same); return; }
                    }
                    if (last.index >= 0) {
                        var cards = qsa('.slider-item a');
                        if (cards[last.index] && isVisible(cards[last.index])) focusEl(cards[last.index]);
                    }
                }

                function checkRoute() {
                    var now = location.pathname;
                    if (route === now) return;
                    var prev = route;
                    var basePath = function (p) { return String(p || '').replace(/\/season-\d+\/?$/, ''); };
                    var seasonOnly = !!prev && basePath(prev) === basePath(now);
                    route = now;
                    window.__cfLastPath = location.pathname;
                    if (seasonOnly) {
                        setTimeout(function () { try { apply(); } catch (e) {} }, 400);
                        return;
                    }
                    window.__cfInitialPageFocus = false;
                    window.__cfResumeDone = false;
                    window.__cfWatchFocusDone = false;
                    window.__cfUserMoved = false;
                    setTimeout(initialFocus, 700);
                    setTimeout(function () { try { apply(); } catch (e) {} }, 1100);
                }

                function applyResume() {
                    if (window.__cfResumeDone) return;
                    if (location.pathname.indexOf('/watch') === -1) return;
                    var params = null;
                    try { params = new URLSearchParams(location.search); } catch (e) {}
                    if (!params) return;
                    var resMin = parseInt(params.get('resume'), 10);
                    if (!resMin || resMin < 1) return;
                    window.__cfResumeDone = true;
                    var started = Date.now();
                    var timer = setInterval(function () {
                        if (Date.now() - started > 12000) { clearInterval(timer); return; }
                        var outer = document.querySelector('iframe');
                        if (!outer) return;
                        var doc = null;
                        try { doc = outer.contentDocument; } catch (e) { return; }
                        var inner = doc && doc.querySelector('iframe[src*="vixcloud"]');
                        if (!inner) return;
                        try {
                            var u = new URL(inner.src);
                            if (u.searchParams.get('minute') === String(resMin)) { clearInterval(timer); return; }
                            u.searchParams.set('minute', resMin);
                            inner.src = u.toString();
                            clearInterval(timer);
                        } catch (e) {}
                    }, 500);
                }

                document.addEventListener('pointerdown', function () { window.__cfUserMoved = true; }, true);

                function apply() {
                    if (!document.body) return;
                    if (!document.getElementById('cf-clean')) {
                        var s = document.createElement('style');
                        s.id = 'cf-clean';
                        s.textContent = ${org.json.JSONObject.quote(css)};
                        (document.head || document.documentElement).appendChild(s);
                    }

                    try {
                        if (localStorage.getItem('premium') !== 'true' ||
                            localStorage.getItem('premium_plus') !== 'true' ||
                            sessionStorage.getItem('premium') !== 'true') {
                            localStorage.setItem('premium', 'true');
                            localStorage.setItem('premium_plus', 'true');
                            localStorage.setItem('isPremium', 'true');
                            localStorage.setItem('subscription', 'premium_plus');
                            sessionStorage.setItem('premium', 'true');
                            sessionStorage.setItem('premium_plus', 'true');
                        }
                    } catch (e) {}

                    document.querySelectorAll('.socials, .tele, a[href*="t.me"], a[href*="telegram"], a[href*="/request-a-title"]').forEach(function (el) {
                        var li = el.closest && el.closest('li');
                        el.classList.add('cf-hidden');
                        if (li) li.classList.add('cf-hidden');
                    });

                    // Fascia Telegram in cima: via la X e i 28px di spazio.
                    document.querySelectorAll('.close-banner, header > a[href*="verifylink.click"], header > a').forEach(function (el) {
                        if (el.querySelector && el.querySelector('.banner')) el.classList.add('cf-hidden');
                    });
                    var layout = document.querySelector('.app-layout');
                    if (layout) {
                        var wrap = layout.parentElement;
                        [layout, wrap].forEach(function (n) {
                            if (!n || !n.style) return;
                            if (n.style.getPropertyValue('--v5a0e01b4') !== '0px') n.style.setProperty('--v5a0e01b4', '0px');
                            if (n.style.getPropertyValue('--v0e944ebe') !== '0px') n.style.setProperty('--v0e944ebe', '0px');
                        });
                    }

                    document.querySelectorAll('.nav-right .nav-item').forEach(function (item) {
                        var t = (item.textContent || '').toLowerCase();
                        if (t.indexOf('english') !== -1 && t.indexOf('italian') !== -1) {
                            item.classList.add('cf-lang');
                        }
                    });

                    var searchItem = document.querySelector('.search-bar-item');
                    if (searchItem && searchItem.getAttribute('tabindex') !== '0') {
                        searchItem.setAttribute('tabindex', '0');
                        searchItem.setAttribute('role', 'button');
                        searchItem.setAttribute('aria-label', 'Cerca');
                    }

                    document.querySelectorAll('.row-header a, .row-header [tabindex]').forEach(function (el) {
                        var href = el.getAttribute('href') || '';
                        if (href.indexOf('browse/genre') !== -1) {
                            if (el.getAttribute('tabindex') !== '0') el.setAttribute('tabindex', '0');
                            if (!el.getAttribute('role')) el.setAttribute('role', 'button');
                        } else {
                            el.setAttribute('tabindex', '-1');
                        }
                    });

                    document.querySelectorAll('.preview-dialog').forEach(function (d) {
                        var ifr = d.querySelector('iframe');
                        if (ifr && ifr.src.indexOf('about:blank') === -1) ifr.src = 'about:blank';
                        d.classList.add('cf-hidden');
                    });
                    try {
                        if (location.pathname.indexOf('/titles/') !== -1) {
                            document.querySelectorAll('.tab-nav .nav-item').forEach(function (t) {
                                if (t.getAttribute('tabindex') !== '0') t.setAttribute('tabindex', '0');
                            });
                        }
                    } catch (e) {}

                    // Trailer: le miniature sono <img> con onClick, non link.
                    // Chrome/WebView non riesce a dare il fuoco a un <img>
                    // (focus() resta sul body), quindi rendiamo focalizzabile
                    // la card che la contiene e con OK clicchiamo l'immagine.
                    document.querySelectorAll('.trailers-tab img.cover-image').forEach(function (img) {
                        img.removeAttribute('tabindex');
                        img.removeAttribute('data-cf-click');
                        var holder = img.closest('.slider-item');
                        if (!holder) return;
                        holder.setAttribute('tabindex', '0');
                        holder.setAttribute('role', 'button');
                        holder.setAttribute('data-cf-trailer', '1');
                        if (!holder.getAttribute('aria-label')) {
                            var nm = holder.querySelector('.details .name');
                            holder.setAttribute('aria-label', nm ? (nm.textContent || 'Trailer') : 'Trailer');
                        }
                    });

                    // Filtri della pagina archivio/genere: trigger e voci sono
                    // <div> con onClick, quindi vanno resi focalizzabili e
                    // attivabili con OK per poter scegliere TUTTI i filtri.
                    document.querySelectorAll('.filters-wrap .filter .dropdown-trigger').forEach(function (el) {
                        if (el.getAttribute('tabindex') !== '0') el.setAttribute('tabindex', '0');
                        if (!el.getAttribute('role')) el.setAttribute('role', 'button');
                        el.setAttribute('data-cf-click', '1');
                        el.setAttribute('data-cf-filter-trigger', '1');
                    });
                    document.querySelectorAll('.filters-wrap .filter .dropdown-wrap .dropdown-item').forEach(function (el) {
                        if (el.getAttribute('tabindex') !== '0') el.setAttribute('tabindex', '0');
                        if (!el.getAttribute('role')) el.setAttribute('role', 'option');
                        el.setAttribute('data-cf-click', '1');
                        el.setAttribute('data-cf-filter-option', '1');
                    });

                    try { checkRoute(); } catch (e) {}
                    try { renderCards(); } catch (e) {}
                    try { renderTitle(); } catch (e) {}
                    try { cfCacheTitleEpisodes(); } catch (e) {}
                    try { applyResume(); } catch (e) {}

                    // Selettore stagioni raggiungibile col telecomando.
                    document.querySelectorAll('.episodes-tab .season-item').forEach(function (el) {
                        if (el.getAttribute('tabindex') !== '0') el.setAttribute('tabindex', '0');
                        if (!el.getAttribute('role')) el.setAttribute('role', 'option');
                    });

                    // Tendina "Generi" della home.
                    var gd = document.querySelector('.genre-dropdown .dropdown-wrap');
                    if (gd && getComputedStyle(gd).display !== 'none') {
                        qsa('.genre-item', gd).forEach(function (el) {
                            if (el.getAttribute('tabindex') !== '0') el.setAttribute('tabindex', '0');
                            if (!el.getAttribute('role')) el.setAttribute('role', 'option');
                        });
                    }

                    // Icone della barra in alto che sono div (ricerca, campanella,
                    // profilo): senza tabindex il telecomando non le raggiunge.
                    qsa('.notification-bar .dropdown-trigger, .btn-profile .dropdown-trigger, .search-bar-item').forEach(function (el) {
                        if (el.getAttribute('tabindex') !== '0') el.setAttribute('tabindex', '0');
                        if (!el.getAttribute('role')) el.setAttribute('role', 'button');
                    });

                    // Dialoghi/avvisi: porta il fuoco sulla X di chiusura.
                    var mo = modalOpen();
                    if (mo) {
                        var mcl = mo.querySelector('.close-dialog');
                        if (mcl) {
                            if (mcl.getAttribute('tabindex') !== '0') mcl.setAttribute('tabindex', '0');
                            mcl.setAttribute('role', 'button');
                            if (!mcl.getAttribute('aria-label')) mcl.setAttribute('aria-label', 'Chiudi');
                        }
                        var ae0 = document.activeElement;
                        if (!ae0 || ae0 === document.body || ae0 === document.documentElement || !mo.contains(ae0)) {
                            if (!window.__cfModalFocusPending) {
                                window.__cfModalFocusPending = true;
                                setTimeout(function () {
                                    window.__cfModalFocusPending = false;
                                    var m2 = modalOpen();
                                    if (!m2) return;
                                    var a2 = document.activeElement;
                                    if (a2 && m2.contains(a2)) return;
                                    var t2 = m2.querySelector('.close-dialog') || modalCandidates(m2)[0];
                                    if (t2) focusEl(t2);
                                }, 160);
                            }
                        }
                    }

                    try {
                        if (window.__cfLastFocus) {
                            var ae = document.activeElement;
                            if (ae && ae.closest && ae.closest('.slider-item')) window.__cfReveal(ae);
                        }
                    } catch (e) {}

                    try { restoreFocus(); } catch (e) {}
                    try { syncHeroControls(); } catch (e) {}
                }

                // ---------- eventi ----------
                document.addEventListener('focusin', function (ev) {
                    var t = ev.target;
                    if (!t || !t.tagName) return;
                    if (t.closest && t.closest('.slider-item') &&
                        t.closest('.episodes-tab, .overview-tab, .details-tab, .trailers-tab')) {
                        window.__cfPaneFocus = t;
                    }
                    if (t.tagName === 'IMG') {
                        var link = t.closest && t.closest('a');
                        if (link) { try { link.focus(); } catch (e) {} }
                        else { try { t.blur(); } catch (e) {} }
                        return;
                    }
                    if (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA') {
                        setTimeout(function () {
                            try {
                                if (window.CFAndroid && CFAndroid.showKeyboard) CFAndroid.showKeyboard();
                            } catch (e) {}
                        }, 60);
                    }
                    var href = (t.getAttribute && t.getAttribute('href')) || '';
                    var idx = -1;
                    if (t.closest && t.closest('.slider-item')) {
                        idx = qsa('.slider-item a').indexOf(t);
                    }
                    window.__cfLastFocus = { href: href, index: idx };
                    window.__cfLastPath = location.pathname;
                    if (t.closest && t.closest('.slider-item')) {
                        try { window.__cfReveal(t); } catch (e) {}
                    }
                    if (t.tagName !== 'A' && t.tagName !== 'BUTTON' && t.tagName !== 'INPUT' &&
                        t.tagName !== 'SELECT' && t.tagName !== 'TEXTAREA' && t.tagName !== 'IFRAME') {
                        var owner = t.closest && t.closest('a, button');
                        if (owner && owner !== t) { try { owner.focus(); } catch (e) {} }
                    }
                }, true);

                // Frecce: navigazione spaziale controllata dall'app.
                document.addEventListener('keydown', function (ev) {
                    window.__cfUserMoved = true;
                    var k = ev.key;
                    if (k !== 'ArrowRight' && k !== 'ArrowLeft' && k !== 'ArrowDown' && k !== 'ArrowUp') return;
                    if (ev.altKey || ev.ctrlKey || ev.metaKey) return;
                    // Sul player le frecce devono arrivare al player (barra controlli).
                    if (location.pathname.indexOf('/watch') !== -1 ||
                        location.pathname.indexOf('/watching') !== -1 ||
                        location.pathname.indexOf('/iframe/') !== -1) return;
                    var t = ev.target;
                    if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT' || t.isContentEditable)) return;
                    var dir = k.replace('Arrow', '').toLowerCase();
                    try { moveFocus(dir); } catch (e) {}
                    ev.preventDefault();
                    ev.stopPropagation();
                }, true);

                // Enter su elementi tab/non-link della pagina titolo: li attiva.
                document.addEventListener('keydown', function (ev) {
                    window.__cfUserMoved = true;
                    if (ev.key !== 'Enter' && ev.key !== ' ') return;
                    if (location.pathname.indexOf('/watch') !== -1 ||
                        location.pathname.indexOf('/watching') !== -1 ||
                        location.pathname.indexOf('/iframe/') !== -1) return;
                    var t = document.activeElement;
                    if (!t || t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT' || t.tagName === 'IFRAME' || t.isContentEditable) return;

                    // Con un dialogo aperto l'OK deve agire solo dentro il dialogo.
                    var mo = modalOpen();
                    if (mo) {
                        ev.preventDefault();
                        ev.stopPropagation();
                        if (!t.closest || !mo.contains(t)) {
                            var mc = mo.querySelector('.close-dialog') || modalCandidates(mo)[0];
                            if (mc) focusEl(mc);
                            return;
                        }
                        cfClick(t);
                        return;
                    }

                    // Elementi cliccabili resi raggiungibili a mano.
                    var cfAttr = function (name) {
                        return t.getAttribute && t.getAttribute(name);
                    };
                    if (cfAttr('data-cf-trailer') === '1' ||
                        (t.closest && t.closest('.trailers-tab'))) {
                        var trImg = t.querySelector && t.querySelector('img.cover-image');
                        if (!trImg && t.closest) {
                            var trCard = t.closest('.slider-item');
                            trImg = trCard && trCard.querySelector('img.cover-image');
                        }
                        if (trImg) {
                            ev.preventDefault();
                            ev.stopPropagation();
                            cfClick(trImg);
                            return;
                        }
                    }
                    if (cfAttr('data-cf-filter-trigger') === '1') {
                        ev.preventDefault();
                        ev.stopPropagation();
                        cfClick(t);
                        setTimeout(function () {
                            var d = t.closest && t.closest('.dropdown');
                            var w = d && d.querySelector('.dropdown-wrap');
                            var items = w ? qsa('.dropdown-item', w).filter(isVisible) : [];
                            if (items.length) focusEl(items[0]);
                        }, 220);
                        return;
                    }
                    if (cfAttr('data-cf-filter-option') === '1') {
                        ev.preventDefault();
                        ev.stopPropagation();
                        var dd = t.closest && t.closest('.dropdown');
                        cfClick(t);
                        setTimeout(function () {
                            var trg = dd && dd.querySelector('.dropdown-trigger');
                            if (trg && isVisible(trg)) focusEl(trg);
                        }, 260);
                        return;
                    }
                    if (cfAttr('data-cf-hero-native') === '1') {
                        ev.preventDefault();
                        ev.stopPropagation();
                        cfClick(t);
                        // Il componente del sito ridisegna il pulsante dopo
                        // il click: riporta il fuoco sul nuovo nodo, altrimenti
                        // il telecomando "perde" la posizione.
                        setTimeout(function () {
                            var mb = document.querySelector('.trailer-preview .mute-button');
                            if (!mb) return;
                            mb.setAttribute('tabindex', '0');
                            mb.setAttribute('role', 'button');
                            mb.setAttribute('data-cf-click', '1');
                            mb.setAttribute('data-cf-hero-native', '1');
                            if (!mb.getAttribute('aria-label')) mb.setAttribute('aria-label', 'Audio anteprima');
                            try { focusEl(mb); } catch (e) {}
                        }, 180);
                        return;
                    }
                    if (cfAttr('data-cf-click') === '1') {
                        ev.preventDefault();
                        ev.stopPropagation();
                        cfClick(t);
                        return;
                    }

                    var clickTarget = null;
                    var kind = '';
                    if (t.matches && t.matches('.tab-nav .nav-item')) { clickTarget = t; kind = 'tab'; }
                    else if (t.matches && t.matches('.season-item')) { clickTarget = t; kind = 'season'; }
                    else if (t.matches && t.matches('.season-trigger')) { clickTarget = t; kind = 'seasonTrig'; }
                    else if (t.matches && t.matches('.genre-trigger')) { clickTarget = t; kind = 'genreTrig'; }
                    else if (t.matches && t.matches('.genre-item')) { clickTarget = t; kind = 'genre'; }
                    else if (t.matches && t.matches('.close-dialog')) { clickTarget = t; kind = 'close'; }
                    else if (t.matches && t.matches('.notification-bar .dropdown-trigger, .btn-profile .dropdown-trigger, .search-bar-item')) { clickTarget = t; kind = 'soft'; }
                    else if (t.closest) {
                        var ti = t.closest('.tab-nav .nav-item');
                        if (ti) { clickTarget = ti; kind = 'tab'; }
                        else {
                            var si = t.closest('.season-item');
                            if (si) { clickTarget = si; kind = 'season'; }
                        }
                    }
                    if (clickTarget && kind === 'genreTrig') {
                        ev.preventDefault();
                        ev.stopPropagation();
                        cfClick(clickTarget);
                        // La tendina viene creata con una transizione: prova
                        // piu' volte a spostare il fuoco sul primo genere.
                        var gTry = 0;
                        (function focusGenre() {
                            gTry++;
                            var gi = genreItems()[0];
                            if (gi) { focusEl(gi); return; }
                            if (gTry < 25) setTimeout(focusGenre, 120);
                        })();
                    } else if (clickTarget && kind === 'genre') {
                        ev.preventDefault();
                        ev.stopPropagation();
                        cfClick(clickTarget);
                    } else if (clickTarget && kind === 'seasonTrig') {
                        ev.preventDefault();
                        ev.stopPropagation();
                        cfClick(clickTarget);
                        setTimeout(function () {
                            var trig = document.querySelector('.episodes-tab .season-trigger');
                            var m = trig && String(trig.textContent || '').match(/(\d+)/);
                            var want = m ? parseInt(m[1], 10) : 1;
                            var items = qsa('.episodes-tab .season-item').filter(isVisible);
                            var pick = null;
                            for (var q = 0; q < items.length; q++) {
                                var tq = String(items[q].textContent || '');
                                var mq = tq.match(/(\d+)/);
                                if (mq && parseInt(mq[1], 10) === want) { pick = items[q]; break; }
                            }
                            pick = pick || items[0];
                            if (pick && isVisible(pick)) focusEl(pick);
                        }, 160);
                    } else if (clickTarget && kind === 'season') {
                        ev.preventDefault();
                        ev.stopPropagation();
                        cfClick(clickTarget);
                        var refocusSeason = function () {
                            var ae2 = document.activeElement;
                            var trivial = !ae2 || ae2 === document.body || ae2 === document.documentElement ||
                                (ae2.closest && ae2.closest('.season-item'));
                            if (!trivial) return;
                            var trig = document.querySelector('.episodes-tab .season-trigger');
                            if (trig && isVisible(trig)) focusEl(trig);
                            try { if (window.__cfApply) window.__cfApply(); } catch (e) {}
                        };
                        setTimeout(refocusSeason, 200);
                        setTimeout(refocusSeason, 500);
                        setTimeout(refocusSeason, 900);
                    } else if (clickTarget && kind === 'close') {
                        ev.preventDefault();
                        ev.stopPropagation();
                        cfClick(clickTarget);
                    } else if (clickTarget && kind === 'soft') {
                        ev.preventDefault();
                        ev.stopPropagation();
                        cfClick(clickTarget);
                    } else if (clickTarget) {
                        ev.preventDefault();
                        ev.stopPropagation();
                        var tabIdx = clickTarget.parentNode
                            ? Array.prototype.indexOf.call(clickTarget.parentNode.children, clickTarget) : -1;
                        try { clickTarget.click(); } catch (e) {}
                        setTimeout(function () {
                            var list = document.querySelectorAll('.tab-nav .nav-item');
                            if (!list.length) return;
                            var target = list[tabIdx] || list[0];
                            if (target) {
                                target.setAttribute('tabindex', '0');
                                try { target.focus(); } catch (e) {}
                            }
                            try { if (window.__cfApply) window.__cfApply(); } catch (e) {}
                            // Aprendo "Trailer" porta subito il fuoco sulla
                            // miniatura: con il telecomando si preme OK una
                            // sola volta e parte il trailer.
                            try {
                                if (clickTarget.classList && clickTarget.classList.contains('trailers')) {
                                    setTimeout(function () {
                                        var trCard = document.querySelector('.trailers-tab .slider-item');
                                        if (trCard && isVisible(trCard)) focusEl(trCard);
                                    }, 260);
                                }
                            } catch (e) {}
                        }, 160);
                    }
                }, true);

                // Invio sulla lente: apre la ricerca e mette il fuoco nel campo.
                document.addEventListener('keydown', function (ev) {
                    window.__cfUserMoved = true;
                    if (ev.key !== 'Enter' && ev.key !== ' ') return;
                    var t = document.activeElement;
                    if (!t) return;
                    if (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.tagName === 'SELECT') return;
                    if (!t.closest || !t.closest('.search-bar-item')) return;
                    ev.preventDefault();
                    ev.stopPropagation();
                    var icon = t.closest('.search-bar-item').querySelector('.search-icon path');
                    if (icon) icon.dispatchEvent(new MouseEvent('click', { bubbles: true, cancelable: true, view: window }));
                    setTimeout(function () {
                        retry(function () {
                            var inp = document.querySelector('.search-bar-item input');
                            if (!inp) return false;
                            inp.focus();
                            return true;
                        }, 6, 250);
                    }, 80);
                }, true);

                // Cache delle puntate del titolo: serve al player per passare
                // alla puntata precedente/successiva senza tornare indietro.
                function cfEpCacheRead() {
                    try {
                        var raw = localStorage.getItem('cf_episodes');
                        if (!raw) return {};
                        var obj = JSON.parse(raw);
                        return obj && typeof obj === 'object' ? obj : {};
                    } catch (e) { return {}; }
                }

                function cfEpCacheWrite(obj) {
                    try { localStorage.setItem('cf_episodes', JSON.stringify(obj)); } catch (e) {}
                }

                function cfCacheTitleEpisodes() {
                    if (location.pathname.indexOf('/titles/') === -1) return;
                    var m = location.pathname.match(/\/titles\/(\d+)/);
                    if (!m) return;
                    var seasons = titleSeasonsFromVue();
                    if (!seasons || !seasons.length) return;
                    var eps = [];
                    for (var i = 0; i < seasons.length; i++) {
                        var sn = Number(seasons[i].number || (i + 1));
                        var list = seasons[i].episodes || [];
                        for (var j = 0; j < list.length; j++) {
                            var e = list[j];
                            if (e && e.id != null) {
                                eps.push({ id: String(e.id), s: sn, n: Number(e.number || (j + 1)) });
                            }
                        }
                    }
                    if (!eps.length) return;
                    eps.sort(function (a, b) { return (a.s - b.s) || (a.n - b.n); });
                    var segs = location.pathname.split('/').filter(function (x) { return !!x; });
                    var slug = segs.length ? segs[segs.length - 1] : '';
                    var all = cfEpCacheRead();
                    var old = all[m[1]];
                    if (old && old.slug === slug && Array.isArray(old.eps) && old.eps.length === eps.length) {
                        var same = true;
                        for (var q = 0; q < eps.length; q++) {
                            if (String(old.eps[q].id) !== eps[q].id) { same = false; break; }
                        }
                        if (same) return;
                    }
                    all[m[1]] = { slug: slug, eps: eps, updated: Date.now() };
                    var keys = Object.keys(all);
                    if (keys.length > 40) {
                        keys.sort(function (a, b) { return (all[a].updated || 0) - (all[b].updated || 0); });
                        for (var d = 0; d < keys.length - 40; d++) delete all[keys[d]];
                    }
                    cfEpCacheWrite(all);
                }

                function cfEpisodeNav(dir) {
                    var pm = location.pathname.match(/\/([a-z]{2})\/watch\/(\d+)/);
                    if (!pm) return false;
                    var lang = pm[1] || 'it';
                    var titleId = pm[2];
                    var rec = cfEpCacheRead()[titleId];
                    if (!rec || !Array.isArray(rec.eps) || !rec.eps.length) return false;
                    var cur = '';
                    try {
                        var qs = new URLSearchParams(location.search);
                        cur = qs.get('e') || qs.get('episode_id') || '';
                    } catch (e) {}
                    if (!cur) {
                        var ifr = document.querySelector('iframe');
                        var mm = ifr && String(ifr.src || '').match(/episode_id=(\d+)/);
                        if (mm) cur = mm[1];
                    }
                    var idx = -1;
                    for (var i = 0; i < rec.eps.length; i++) {
                        if (cur && String(rec.eps[i].id) === String(cur)) { idx = i; break; }
                    }
                    if (idx === -1) {
                        var se = String(document.title || '').match(/S(\d+)\s*:\s*E(\d+)/i);
                        if (se) {
                            for (var j = 0; j < rec.eps.length; j++) {
                                if (Number(rec.eps[j].s) === parseInt(se[1], 10) &&
                                    Number(rec.eps[j].n) === parseInt(se[2], 10)) { idx = j; break; }
                            }
                        }
                    }
                    if (idx === -1) return false;
                    var target = rec.eps[idx + (dir === 'next' ? 1 : -1)];
                    if (!target) return false;
                    location.replace('/' + lang + '/watch/' + titleId + '?e=' + target.id);
                    return true;
                }

                // Salvataggio automatico della posizione.
                window.addEventListener('message', function (e) {
                    if (typeof e.data === 'string' && e.data.indexOf('CF_EP_NAV:') === 0) {
                        try { cfEpisodeNav(e.data.slice(10)); } catch (err) {}
                        return;
                    }
                    if (typeof e.data === 'string' && e.data.indexOf('CF_PLAYER_OVERLAY_CLOSED:') === 0) {
                        try {
                            if (window.CFAndroid && CFAndroid.setPlayerOverlayClosed) {
                                CFAndroid.setPlayerOverlayClosed(e.data.slice(-1) === '1');
                            }
                        } catch (err) {}
                        return;
                    }
                    if (typeof e.data === 'string' &&
                        (e.data === 'CF_PLAYER_CONTROLS:1' || e.data === 'CF_PLAYER_CONTROLS:0')) {
                        try {
                            if (window.CFAndroid && CFAndroid.setPlayerControls) {
                                CFAndroid.setPlayerControls(e.data.slice(-1) === '1');
                            }
                        } catch (err) {}
                        return;
                    }
                    if (typeof e.data === 'string' && e.data.indexOf('CF_HERO_MUTED:') === 0) {
                        var mutedNow = e.data.slice(-1) === '1';
                        qsa('.cf-hero-mute').forEach(function (b) {
                            try { setHeroMuteIcon(b, mutedNow); } catch (err) {}
                        });
                        return;
                    }
                    if (typeof e.data !== 'string' || e.data.indexOf('WATCHTIME_UPDATE:') !== 0) return;
                    var parts = e.data.split(':');
                    var min = parseInt(parts[1], 10);
                    var dur = parseInt(parts[2], 10);
                    if (!min || !dur || min < 1) return;
                    var m = location.pathname.match(/\/(?:watch|titles)\/(\d+)/);
                    if (!m) return;
                    var id = m[1];
                    var ep = '';
                    try { ep = new URLSearchParams(location.search).get('episode_id') || ''; } catch (e) {}
                    if (!ep) {
                        try { ep = new URLSearchParams(location.search).get('e') || ''; } catch (e) {}
                    }
                    if (!ep) {
                        var ifr = document.querySelector('iframe');
                        var mm = ifr && (ifr.src || '').match(/episode_id=(\d+)/);
                        if (mm) ep = mm[1];
                    }
                    var h1 = document.querySelector('h1');
                    var name = (h1 ? String(h1.textContent || '').trim() : '') ||
                        String(document.title || '').replace(/\s*[-|].*$/, '').trim();
                    try {
                        var se = String(document.title || '').match(/S\d+\s*:\s*E\d+/i);
                        if (se && name.toUpperCase().indexOf(se[0].toUpperCase()) === -1) {
                            name = (name ? name + ' ' : '') + se[0].toUpperCase();
                        }
                    } catch (e) {}
                    var img = document.querySelector('.cover-image') || document.querySelector('.box-16x9 img');
                    var poster = img ? (img.currentSrc || img.src || '') : '';
                    var saveId = ep ? (id + ':' + ep) : id;
                    if (window.CFAndroid && CFAndroid.saveWatchProgress) {
                        try { CFAndroid.saveWatchProgress(saveId, min, dur, name, poster, ep); } catch (e) {}
                    }
                    histAt = 0;
                }, true);

                // Evita l'apertura delle anteprime al passaggio del cursore/focus.
                ['mouseover', 'mouseenter'].forEach(function (type) {
                    document.addEventListener(type, function (ev) {
                        var t = ev.target;
                        if (t && t.closest && t.closest('.slider-item')) ev.stopImmediatePropagation();
                    }, true);
                });

                // La SPA ricrea spesso le righe: aggiorna con calma.
                // Lo script parte a inizio documento, quando <html> puo' non
                // esistere ancora: in quel caso si riprova.
                var scheduled = false;
                var obs = new MutationObserver(function () {
                    if (scheduled) return;
                    scheduled = true;
                    setTimeout(function () {
                        scheduled = false;
                        try { apply(); } catch (e) {}
                    }, 900);
                });
                (function startObs() {
                    var root = document.documentElement;
                    if (!root) { setTimeout(startObs, 40); return; }
                    try { obs.observe(root, { childList: true, subtree: true }); } catch (e) {}
                })();

                // Indietro intelligente: esce dal player e dal titolo senza
                // riaprire il film e, quando la cronologia e' finita, chiude l'app.
                window.__cfSmartBack = function () {
                    try {
                        if (window.history.length <= 1) return false;
                        var tries = 0;
                        function isPlayer(u) {
                            return u.indexOf('/watch') !== -1 ||
                                u.indexOf('/watching') !== -1 ||
                                u.indexOf('/iframe/') !== -1;
                        }
                        function closeApp() {
                            try { if (window.CFAndroid && CFAndroid.closeApp) CFAndroid.closeApp(); } catch (e) {}
                        }
                        function go() {
                            if (window.history.length <= 1 || tries >= 4) { closeApp(); return; }
                            tries++;
                            var before = location.pathname + location.search;
                            window.history.back();
                            var waited = 0;
                            var timer = setInterval(function () {
                                waited += 120;
                                var now = location.pathname + location.search;
                                if (now !== before) {
                                    clearInterval(timer);
                                    if (isPlayer(now)) go();
                                    return;
                                }
                                if (waited >= 1200) {
                                    clearInterval(timer);
                                    // Stessa pagina: la cronologia e' finita.
                                    closeApp();
                                }
                            }, 120);
                        }
                        go();
                        return true;
                    } catch (e) { return false; }
                };

                window.addEventListener('pageshow', function (ev) {
                    if (!ev.persisted) return;
                    setTimeout(function () {
                        try { apply(); } catch (e) {}
                        try { initialFocus(true); } catch (e) {}
                    }, 450);
                });

                window.__cfCloseSeason = function () {
                    try {
                        var trig = document.querySelector('.episodes-tab .season-trigger');
                        var wrap = document.querySelector('.episodes-tab .dropdown-wrap');
                        if (trig && wrap && isVisible(wrap)) {
                            cfClick(trig);
                            setTimeout(function () { focusEl(trig); }, 160);
                            return true;
                        }
                    } catch (e) {}
                    return false;
                };

                window.__cfCloseGenre = function () {
                    try {
                        if (!genreWrap()) return false;
                        var gt = document.querySelector('.genre-trigger');
                        if (gt) { cfClick(gt); setTimeout(function () { focusEl(gt); }, 160); }
                        return true;
                    } catch (e) {}
                    return false;
                };

                window.__cfCloseModal = function () {
                    try {
                        var mo = modalOpen();
                        if (!mo) return false;
                        var c = mo.querySelector('.close-dialog');
                        var bd = mo.querySelector('.modal-background') || mo.querySelector('.modal-backdrop');
                        if (c) { cfClick(c); }
                        else if (bd) { cfClick(bd); }
                        else return false;
                        setTimeout(function () {
                            var ae = document.activeElement;
                            if (ae && ae !== document.body && ae !== document.documentElement) return;
                            var trCard = window.__cfTrailerCard;
                            if (trCard && trCard.isConnected && isVisible(trCard)) { focusEl(trCard); return; }
                            var pref = document.querySelector('#cf-resume-play, .slider-item a, a.play, .navbar-toggler');
                            if (pref && isVisible(pref)) focusEl(pref);
                        }, 220);
                        return true;
                    } catch (e) {}
                    return false;
                };

                // ------------------------------------------------------------
                // Trailer: il sito apre un iframe YouTube che con il
                // telecomando non riceve il click "play". Lo facciamo
                // partire da solo e segnaliamo all'app che il modal e'
                // aperto, cosi' OK diventa play/pausa e Back lo chiude.
                // ------------------------------------------------------------
                function trailerModal() {
                    var mods = qsa('.modal');
                    for (var i = 0; i < mods.length; i++) {
                        var m = mods[i];
                        if (!isVisible(m)) continue;
                        var f = m.querySelector('iframe');
                        if (!f) continue;
                        var src = f.getAttribute('src') || '';
                        if (src.indexOf('youtube') === -1 && src.indexOf('youtu.be') === -1) continue;
                        return { modal: m, iframe: f };
                    }
                    return null;
                }

                // Stato del player YouTube: l'iframe API manda eventi
                // "infoDelivery" con currentTime mentre il video va.
                // Se il tempo avanza il trailer sta suonando.
                window.__cfYtState = -1;
                window.__cfYtTime = -1;
                window.__cfYtSeenAt = 0;
                window.__cfYtPlaying = false;
                window.addEventListener('message', function (e) {
                    try {
                        var d = e.data;
                        if (typeof d === 'string' && d.charAt(0) === '{') d = JSON.parse(d);
                        if (!d) return;
                        if (d.event === 'onStateChange' && typeof d.info === 'number') {
                            window.__cfYtState = d.info;
                            if (d.info === 1 || d.info === 3) window.__cfYtPlaying = true;
                            if (d.info === 0 || d.info === 2) window.__cfYtPlaying = false;
                        }
                        if (d.event === 'infoDelivery' && d.info) {
                            if (typeof d.info.playerState === 'number') {
                                window.__cfYtState = d.info.playerState;
                            }
                            var ct = d.info.currentTime;
                            if (typeof ct === 'number') {
                                if (window.__cfYtTime >= 0 && ct > window.__cfYtTime + 0.04) {
                                    window.__cfYtPlaying = true;
                                    window.__cfYtState = 1;
                                }
                                window.__cfYtTime = ct;
                                window.__cfYtSeenAt = Date.now();
                            }
                        }
                    } catch (err) {}
                });

                function ytListen(f) {
                    try {
                        f.contentWindow.postMessage(
                            JSON.stringify({ event: 'listening', id: 'cfTrailer', channel: 'widget' }), '*');
                    } catch (e) {}
                }

                // OK sul trailer: play/pausa via API di YouTube, cosi' il
                // telecomando funziona anche dentro l'iframe.
                window.__cfTrailerToggle = function () {
                    var tr = null;
                    try { tr = trailerModal(); } catch (e) {}
                    if (!tr || !tr.iframe) return false;
                    var now = Date.now();
                    var playing = !!window.__cfYtPlaying &&
                        (now - (window.__cfYtSeenAt || 0) < 2500);
                    if (window.__cfYtState === 2 || window.__cfYtState === 0) playing = false;
                    if (window.__cfYtState === 1 || window.__cfYtState === 3) {
                        if (now - (window.__cfYtSeenAt || 0) < 2500) playing = true;
                    }
                    // Se si preme OK due volte di fila, inverti rispetto
                    // all'ultimo comando invece di fidarti dello stato
                    // (gli eventi del player arrivano con qualche ms di ritardo).
                    if (window.__cfYtLastAction && now - (window.__cfYtToggleAt || 0) < 1600) {
                        playing = window.__cfYtLastAction === 'play';
                    }
                    var func = playing ? 'pauseVideo' : 'playVideo';
                    try {
                        tr.iframe.contentWindow.postMessage(
                            JSON.stringify({ event: 'command', func: func, args: [] }), '*');
                    } catch (e) { return false; }
                    window.__cfYtLastAction = playing ? 'pause' : 'play';
                    window.__cfYtToggleAt = now;
                    window.__cfYtPlaying = !playing;
                    window.__cfYtState = playing ? 2 : 1;
                    window.__cfYtSeenAt = now;
                    return true;
                };

                function syncTrailer() {
                    var tr = null;
                    try { tr = trailerModal(); } catch (e) {}
                    var open = !!tr;
                    if (open) {
                        var f = tr.iframe;
                        if (!window.__cfTrailerWasOpen) {
                            window.__cfTrailerWasOpen = true;
                            window.__cfTrailerCard = document.querySelector('.trailers-tab .slider-item') || window.__cfPaneFocus || null;
                        }
                        if (f.getAttribute('data-cf-trail-ready') !== '1') {
                            f.setAttribute('data-cf-trail-ready', '1');
                            f.setAttribute('tabindex', '0');
                            try {
                                var u = new URL(f.src, location.href);
                                u.searchParams.set('autoplay', '1');
                                u.searchParams.set('enablejsapi', '1');
                                u.searchParams.set('playsinline', '1');
                                u.searchParams.set('rel', '0');
                                f.src = u.toString();
                            } catch (e) {}
                            setTimeout(function () { ytListen(f); }, 600);
                            setTimeout(function () { ytListen(f); }, 1600);
                            setTimeout(function () {
                                try {
                                    f.contentWindow.postMessage(
                                        JSON.stringify({ event: 'command', func: 'playVideo', args: [] }), '*');
                                } catch (e) {}
                            }, 1400);
                            setTimeout(function () {
                                try { if (document.activeElement !== f) f.focus(); } catch (e) {}
                            }, 600);
                        } else if (open && Math.random() < 0.25) {
                            ytListen(f);
                        }
                    }
                    if (window.__cfTrailerOpen !== open) {
                        window.__cfTrailerOpen = open;
                        if (!open) {
                            window.__cfTrailerWasOpen = false;
                            var backCard = window.__cfTrailerCard;
                            if (backCard) {
                                setTimeout(function () {
                                    try {
                                        if (backCard.isConnected && isVisible(backCard)) focusEl(backCard);
                                    } catch (e) {}
                                }, 260);
                            }
                        }
                        try {
                            if (window.CFAndroid && CFAndroid.setTrailerOpen) CFAndroid.setTrailerOpen(open);
                        } catch (e) {}
                    }
                }
                window.__cfSyncTrailer = syncTrailer;
                setInterval(syncTrailer, 400);

                window.__cfApply = apply;
                setInterval(apply, 10000);
                setInterval(function () { try { syncHeroControls(); } catch (e) {} }, 1200);
                checkRoute();
                apply();
                syncHeroControls();
                initialFocus();
            })();
        """.trimIndent()

        view?.evaluateJavascript(js, null)
    }

    // ------------------------------------------------------------------
    // Input del telecomando
    // ------------------------------------------------------------------

    private var customView: android.view.View? = null
    private var fullscreenCallback: android.webkit.WebChromeClient.CustomViewCallback? = null
    private lateinit var rootLayout: android.widget.FrameLayout
    private var lastPlayTap = 0L

    private fun isPlayerUrl(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("/watch/") || u.contains("/watch?") || u.contains("/watching") ||
            u.contains("/iframe/") || u.contains("/iframe?") || u.contains("vixcloud.cc")
    }

    private fun isPlayerPage(): Boolean = isPlayerUrl(currentPageUrl)

    private fun hideFullscreen() {
        val cv = customView ?: return
        customView = null
        try { rootLayout.removeView(cv) } catch (_: Exception) {}
        webView.visibility = android.view.View.VISIBLE
        try { fullscreenCallback?.onCustomViewHidden() } catch (_: Exception) {}
        fullscreenCallback = null
        webView.requestFocus()
        webView.evaluateJavascript(
            "try{if(window.__cfFocusPlayer)window.__cfFocusPlayer();}catch(e){}", null
        )
    }

    private fun handleBack() {
        if (customView != null) hideFullscreen()
        playerControlsActive = false
        val afterOverlayDelay = 260L
        val runFallback = Runnable {
            runOnUiThread {
                if (android.os.SystemClock.uptimeMillis() - playerOverlayJustClosedAt < 700) return@runOnUiThread
                webView.evaluateJavascript(
                    "(function(){try{" +
                        "if(window.__cfCloseGenre&&window.__cfCloseGenre())return 'genre';" +
                        "if(window.__cfCloseSeason&&window.__cfCloseSeason())return 'season';" +
                        "if(window.__cfCloseModal&&window.__cfCloseModal())return 'modal';" +
                        "}catch(e){}" +
                        "var sb=document.querySelector('.sidebar-content');" +
                        "if(!sb)return false;" +
                        "var s=getComputedStyle(sb);" +
                        "if(s.visibility==='hidden'||s.display==='none')return false;" +
                        "var r=sb.getBoundingClientRect();if(r.right<=4||r.width<=4)return false;" +
                        "var t=document.querySelector('.navbar-toggler');if(t)t.click();return true;})()"
                ) { result ->
                    runOnUiThread {
                        if (result != null && result.contains("true")) return@runOnUiThread
                        if (result != null && (result.contains("season") || result.contains("modal") || result.contains("genre"))) return@runOnUiThread
                        webView.evaluateJavascript(
                            "try{(typeof window.__cfSmartBack==='function')?window.__cfSmartBack():false}catch(e){false}"
                        ) { r ->
                            runOnUiThread {
                                if (r == null || !r.contains("true")) finish()
                            }
                        }
                    }
                }
            }
        }
        if (isPlayerPage()) {
            webView.evaluateJavascript(
                "(function(){try{var f=document.querySelector('iframe');var w=f&&f.contentWindow;if(w)w.postMessage('CF_CLOSE_OVERLAY','*');try{var d=f&&f.contentDocument;var i=d&&d.querySelector('iframe[src*=\\\"vixcloud\\\"]');if(i&&i.contentWindow)i.contentWindow.postMessage('CF_CLOSE_OVERLAY','*');}catch(e){}}catch(e){}return true;})()",
                null
            )
            webView.postDelayed(runFallback, afterOverlayDelay)
        } else {
            webView.post(runFallback)
        }
    }

    private fun tapCenter() {
        val w = webView.width
        val h = webView.height
        if (w <= 0 || h <= 0) return
        val now = android.os.SystemClock.uptimeMillis()
        val x = w / 2f
        val y = h / 2f
        val down = android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
        val up = android.view.MotionEvent.obtain(now, now + 60, android.view.MotionEvent.ACTION_UP, x, y, 0)
        try {
            webView.dispatchTouchEvent(down)
            webView.dispatchTouchEvent(up)
        } catch (_: Exception) {
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    private fun playPause() {
        val now = System.currentTimeMillis()
        if (now - lastPlayTap < 400) return
        lastPlayTap = now
        webView.evaluateJavascript(
            "(function(){var a=document.activeElement;" +
                "if(!a||a===document.body||a===document.documentElement||a.tagName==='IFRAME')return 'player';" +
                "var n=a.tagName;var r=a.getAttribute&&a.getAttribute('role');" +
                "return (n==='A'||n==='BUTTON'||n==='INPUT'||n==='SELECT'||n==='TEXTAREA'||r==='button')?'ui':'player';})()"
        ) { result ->
            runOnUiThread {
                if (result != null && result.contains("ui")) {
                    webView.dispatchKeyEvent(android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER))
                    webView.dispatchKeyEvent(android.view.KeyEvent(
                        android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER))
                } else {
                    tapCenter()
                }
            }
        }
    }

    private fun forwardPlayerKey(dir: String) {
        val js = "(function(){var d='" + dir + "';function s(w){try{w.postMessage('CF_KEY:'+d,'*');}catch(e){}}" +
            "s(window);var fs=document.querySelectorAll('iframe');" +
            "for(var i=0;i<fs.length;i++){try{s(fs[i].contentWindow);var doc=fs[i].contentDocument;" +
            "if(doc){var gs=doc.querySelectorAll('iframe');for(var j=0;j<gs.length;j++)s(gs[j].contentWindow);}}catch(e){}}return 1;})()"
        try {
            webView.evaluateJavascript(js, null)
        } catch (_: Exception) {
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
            // Intercetta sia DOWN che UP: in passato il DOWN arrivava al WebView
            // e poteva far ripartire il player.
            if (event.action == android.view.KeyEvent.ACTION_UP) handleBack()
            return true
        }
        if (isPlayerPage()) {
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_DPAD_DOWN,
                android.view.KeyEvent.KEYCODE_DPAD_UP,
                android.view.KeyEvent.KEYCODE_DPAD_LEFT,
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        val dir = when (event.keyCode) {
                            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> "down"
                            android.view.KeyEvent.KEYCODE_DPAD_UP -> "up"
                            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> "left"
                            else -> "right"
                        }
                        forwardPlayerKey(dir)
                    }
                    return true
                }
                android.view.KeyEvent.KEYCODE_DPAD_CENTER,
                android.view.KeyEvent.KEYCODE_ENTER -> {
                    if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        if (playerControlsActive) forwardPlayerKey("enter") else playPause()
                    }
                    return true
                }
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) playPause()
                    return true
                }
                // Tasto "menu" (☰) del telecomando: apre il cambio server.
                android.view.KeyEvent.KEYCODE_MENU -> {
                    if (event.action == android.view.KeyEvent.ACTION_DOWN) forwardPlayerKey("server")
                    return true
                }
            }
        }
        // Modal trailer aperto: YouTube sta dentro un iframe e non riceve
        // il telecomando. OK diventa play/pausa via API JavaScript,
        // Back chiude il modal tramite il percorso normale.
        if (trailerOpen && !isPlayerPage()) {
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_DPAD_CENTER,
                android.view.KeyEvent.KEYCODE_ENTER,
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        webView.evaluateJavascript(
                            "try{(window.__cfTrailerToggle&&window.__cfTrailerToggle())||false}catch(e){false}"
                        ) { r ->
                            if (r == null || !r.contains("true")) runOnUiThread { tapCenter() }
                        }
                    }
                    return true
                }
            }
        }
        return try {
            webView.dispatchKeyEvent(event) || super.dispatchKeyEvent(event)
        } catch (_: Exception) {
            super.dispatchKeyEvent(event)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    private fun applyImmersiveMode() {
        try {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                    android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                    android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        } catch (_: Exception) {
        }
    }

    override fun onPause() {
        super.onPause()
        try { webView.onPause() } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        try { webView.onResume() } catch (_: Exception) {}
        applyImmersiveMode()
    }

    override fun onDestroy() {
        try { webView.destroy() } catch (_: Exception) {}
        super.onDestroy()
    }
}
