#!/bin/sh
# Auto-aggiornamento CineFeed sul VPS: scarica da GitHub gli script iniettati
# e il proxy. Le TV Tizen caricano il sito dal proxy, quindi ricevono le
# modifiche senza reinstallare nulla sul televisore.
set -u

REPO_RAW="https://raw.githubusercontent.com/Glorius0111/bot-calcio/main/cinefeed"
WORK="/opt/cinefeed"
TMP="/tmp/cinefeed-update.$$"
mkdir -p "$TMP" || exit 0
trap 'rm -rf "$TMP"' EXIT

fetch() {
  # $1 = percorso nel repo, $2 = nome file locale
  curl -fsSL --max-time 15 -H "Cache-Control: no-cache" \
    "$REPO_RAW/$1?t=$(date +%s)" -o "$TMP/$2" 2>/dev/null
}

# 1) Script iniettati (fallback locale + copia nel container)
for f in key-shim.js page.js page.css player-bridge.js; do
  if fetch "inject/$f" "$f" && [ -s "$TMP/$f" ]; then
    if ! cmp -s "$TMP/$f" "$WORK/inject/$f"; then
      cp -f "$TMP/$f" "$WORK/inject/$f"
      docker cp "$WORK/inject/$f" "cinefeed-proxy:/app/inject/$f" >/dev/null 2>&1 || true
      echo "$(date -Is) updated inject/$f"
    fi
  fi
done

# 2) Codice del proxy: riavvia solo se cambia ed e' valido
if fetch "proxy/cinefeed_proxy.py" "cinefeed_proxy.py" && [ -s "$TMP/cinefeed_proxy.py" ]; then
  if ! cmp -s "$TMP/cinefeed_proxy.py" "$WORK/cinefeed_proxy.py"; then
    if python3 -m py_compile "$TMP/cinefeed_proxy.py" >/dev/null 2>&1; then
      cp -f "$WORK/cinefeed_proxy.py" "$WORK/cinefeed_proxy.py.bak" 2>/dev/null || true
      cp -f "$TMP/cinefeed_proxy.py" "$WORK/cinefeed_proxy.py"
      docker cp "$WORK/cinefeed_proxy.py" "cinefeed-proxy:/app/cinefeed_proxy.py" >/dev/null 2>&1
      docker restart cinefeed-proxy >/dev/null 2>&1
      sleep 3
      if docker ps --filter name=cinefeed-proxy --filter status=running --format '{{.Names}}' | grep -q cinefeed-proxy; then
        echo "$(date -Is) updated proxy and restarted"
      else
        echo "$(date -Is) restart failed, rollback"
        cp -f "$WORK/cinefeed_proxy.py.bak" "$WORK/cinefeed_proxy.py"
        docker cp "$WORK/cinefeed_proxy.py" "cinefeed-proxy:/app/cinefeed_proxy.py" >/dev/null 2>&1
        docker restart cinefeed-proxy >/dev/null 2>&1
      fi
    fi
  fi
fi
