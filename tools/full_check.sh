#!/data/data/com.termux/files/usr/bin/bash
# ISP TV network check, run in Termux on a phone on the same Wi-Fi as the TV (Bangladesh network).
# Checks what the app depends on outside itself: the local ISP server search (scanner), the known BDIX
# servers, the public playlists ("সব চ্যানেল"), the radio streams, the YouTube live links and Jatrapala.
# It does not test the app's screens or player; those are tested by the emulator stress test and on the TV.
# Use:  curl -sL https://raw.githubusercontent.com/majed6222/isp-tv-android/main/tools/full_check.sh | bash
# Quicker run without the subnet search:  ... | bash -s -- quick
{ command -v jq && command -v ip && command -v curl; } >/dev/null 2>&1 || { echo "installing tools (first time only)…"; pkg install -y curl jq iproute2 >/dev/null 2>&1; }
QUICK=$1
RAW=https://raw.githubusercontent.com/majed6222/isp-tv-android/main
UA="Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
OUT=$HOME/isptv_check.txt
T=$(mktemp -d)
hint='channel_logo|/api/channels|LiveTV|live tv|live-tv|iptv|\.m3u8|videojs|hls\.js|#EXTM3U'

probe() { # url -> "url|status|kind|channels"
  local u=$1 page code kind n
  code=$(curl -sL --max-redirs 3 -m 6 -A "$UA" -o $T/pg.$$ -w "%{http_code}" "$u" 2>/dev/null)
  [ "$code" = "000" ] && return
  kind=web; n=0
  if grep -q "#EXTM3U" $T/pg.$$ 2>/dev/null; then kind=m3u; n=$(grep -c "^#EXTINF" $T/pg.$$)
  elif grep -qiE "$hint" $T/pg.$$ 2>/dev/null; then kind=live-hint
    a=$(curl -s -m 4 -A "$UA" "${u%/}/api/channels" 2>/dev/null | jq 'if type=="array" then length elif .channels then (.channels|length) elif .data then (.data|length) else 0 end' 2>/dev/null)
    [ -n "$a" ] && [ "$a" != "0" ] && { kind=api; n=$a; }
  fi
  echo "$u|$code|$kind|$n"
  rm -f $T/pg.$$
}
export -f probe; export UA T hint

{
echo "ISP TV network check $(date '+%Y-%m-%d %H:%M')"
echo
echo "== 1. Network"
ME=$(ip -4 addr 2>/dev/null | grep -oE 'inet (10|172|192)\.[0-9.]+' | grep -v '127\.' | head -1 | cut -d' ' -f2)
GW=$(ip route 2>/dev/null | awk '/default/ {print $3; exit}')
echo "this phone: ${ME:-unknown}   router: ${GW:-unknown (Android hides it; not a problem)}"
curl -s -m 6 "https://ipwho.is/?fields=ip,connection" | jq -r '"public IP: \(.ip)   ISP: \(.connection.isp // "?") AS\(.connection.asn // "?") \(.connection.domain // "")"' 2>/dev/null

curl -s -m 10 $RAW/app/src/main/assets/config.json -o $T/config.json
PORTS=$(jq -r '.scan.ports // "80,8080,8000,8001,8081,8090,8096,8888,9000,9090"' $T/config.json 2>/dev/null)
[ -z "$PORTS" ] && PORTS="80,8080,8000,8001,8081,8090,8096,8888,9000,9090"

echo
echo "== 2. Scanner: the phone's own network block (ports $PORTS)"
if [ "$QUICK" = "quick" ] || [ -z "$ME" ]; then echo "skipped"; else
  BLOCK=${ME%.*}
  for h in $(seq 1 254); do for p in ${PORTS//,/ }; do
    if [ "$p" = "80" ]; then echo "http://$BLOCK.$h/"; else echo "http://$BLOCK.$h:$p/"; fi
  done; done > $T/targets.txt
  echo "asking $(wc -l < $T/targets.txt) addresses (a few minutes)…"
  xargs -P 64 -I{} bash -c 'probe "$@"' _ {} < $T/targets.txt > $T/found.txt 2>/dev/null
  echo "web servers answering: $(wc -l < $T/found.txt)"
  echo "look like live TV:"
  grep -E '\|(m3u|api|live-hint)\|' $T/found.txt | sed 's/|/  /g' || echo "  none"
fi

echo
echo "== 3. Known BDIX servers (bdix_live.txt) and the ISP server the app always tries"
{ echo "http://172.17.50.112/"; curl -s -m 10 $RAW/app/src/main/assets/bdix_live.txt | grep -vE '^\s*(#|$)' | cut -f1; } > $T/known.txt
echo "listed: $(wc -l < $T/known.txt)"
xargs -P 32 -I{} bash -c 'probe "$@"' _ {} < $T/known.txt > $T/known_ok.txt 2>/dev/null
echo "answering from this network: $(wc -l < $T/known_ok.txt)"
sed 's/|/  /g' $T/known_ok.txt

echo
echo "== 4. Public playlists (সব চ্যানেল): list, channels, 15 sample links each"
curl -s -m 10 $RAW/app/src/main/assets/playlists.json | jq -r '.[] | select((.flags.radio // false) | not) | "\(.name)|\(.url)"' > $T/lists.txt
while IFS='|' read -r name url; do
  code=$(curl -sL -m 15 -A "$UA" -o $T/l.m3u -w "%{http_code}" "$url")
  n=$(grep -c "^#EXTINF" $T/l.m3u 2>/dev/null)
  ok=0; tried=0
  for link in $(grep -vE '^#|^\s*$' $T/l.m3u | shuf -n 15 2>/dev/null); do
    tried=$((tried+1))
    c=$(curl -s -m 5 -A "$UA" -r 0-2000 -o /dev/null -w "%{http_code}" "$link")
    case $c in 200|206) ok=$((ok+1));; esac
  done
  echo "$name: HTTP $code, $n channels, sample links working $ok/$tried"
done < $T/lists.txt

echo
echo "== 5. Radio (bd_fm.m3u): answers, and whether it sends song names (ICY)"
curl -s -m 10 $RAW/app/src/main/assets/bd_fm.m3u > $T/fm.m3u
awk -F, '/^#EXTINF/ {name=$NF; next} /^http/ {print name "|" $0}' $T/fm.m3u | while IFS='|' read -r name url; do
  h=$(curl -s -m 6 -A "$UA" -H "Icy-MetaData: 1" -D - -o /dev/null -r 0-1 "$url" 2>/dev/null | tr -d '\r')
  code=$(echo "$h" | awk '/^HTTP/ {c=$2} END {print c}')
  icy=$(echo "$h" | grep -qi '^icy-metaint' && echo "song names: yes" || echo "song names: no")
  echo "${code:-000}  $icy  $name"
done

echo
echo "== 6. YouTube live links (youtube.json): live now?"
curl -s -m 10 $RAW/app/src/main/assets/youtube.json | jq -r '.[] | "\(.name)|\(.url // "")|\(.channelId // "")"' | while IFS='|' read -r name url cid; do
  [ -z "$url" ] && [ -n "$cid" ] && url="https://www.youtube.com/channel/$cid/live"
  [ -z "$url" ] && { echo "no-link  $name"; continue; }
  page=$(curl -sL -m 12 -A "$UA" -H "Accept-Language: en" -b "CONSENT=YES+1; SOCS=CAI" "$url")
  if echo "$page" | grep -qE '"isLiveNow":true|"isLive":true|hlsManifestUrl'; then s=LIVE
  elif echo "$page" | grep -qE '"status":"(ERROR|UNPLAYABLE|LOGIN_REQUIRED)"'; then s=GONE
  elif [ ${#page} -lt 20000 ]; then s=unknown
  else s=not-live; fi
  echo "$s  $name"
done
echo
echo "== 7. Jatrapala (summary; tools/jatra_check.sh gives every channel)"
code=$(curl -s -m 20 -A "$UA" -o $T/j.html -w "%{http_code}" http://jatrapala.com/live-tv.html)
pages=$(grep -oE 'href="[^"]*/live-tv/[^"/]+\.html"' $T/j.html | sort -u | wc -l)
echo "list page HTTP $code, channel pages $pages"
} 2>&1 | tee $OUT
echo
echo "Saved to $OUT  (share: termux-share $OUT)"
rm -rf $T
