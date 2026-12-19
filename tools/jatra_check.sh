#!/data/data/com.termux/files/usr/bin/bash
# Jatrapala stream check, run in Termux on a phone on the Bangladesh network.
# For each channel: does its page give a stream link, does the link answer, what kind of video it is.
# Use:  curl -sL https://raw.githubusercontent.com/majed6222/isp-tv-android/main/tools/jatra_check.sh | bash
command -v ffprobe >/dev/null || pkg install -y ffmpeg >/dev/null 2>&1
command -v curl >/dev/null || pkg install -y curl >/dev/null 2>&1
UA="Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
OUT=$HOME/jatra_report.txt
TMP=$(mktemp -d)
{
echo "Jatrapala check $(date '+%Y-%m-%d %H:%M')"
code=$(curl -s -m 20 -A "$UA" -o $TMP/list.html -w "%{http_code}" http://jatrapala.com/live-tv.html)
echo "list page: HTTP $code, $(wc -c < $TMP/list.html) bytes"
grep -oE 'href="[^"]*/live-tv/[^"]+\.html"[^>]*>[^<]*' $TMP/list.html | sed -E 's/href="([^"]+)"[^>]*>(.*)/\1|\2/' | sort -u > $TMP/pages.txt
echo "channel pages: $(wc -l < $TMP/pages.txt)"
if [ ! -s $TMP/pages.txt ]; then echo "--- start of list page:"; head -c 1500 $TMP/list.html; echo; fi
echo "result | HTTP | video | channel | stream"
while IFS='|' read -r page name; do
  case $page in http*) ;; *) page="http://jatrapala.com$page";; esac
  curl -s -m 15 -A "$UA" "$page" -o $TMP/p.html
  src=$(grep -oE '"source"[[:space:]]*:[[:space:]]*"[^"]+"' $TMP/p.html | head -1 | sed -E 's/.*:[[:space:]]*"([^"]+)"/\1/; s#\\/#/#g')
  [ -z "$src" ] && src=$(grep -oE 'https?:[^"'"'"' ]+\.(m3u8|mpd)[^"'"'"' ]*' $TMP/p.html | head -1 | sed 's#\\/#/#g')
  if [ -z "$src" ]; then
    echo "NO-LINK | - | - | $name | iframe: $(grep -oE '<iframe[^>]+src="[^"]+"' $TMP/p.html | head -1 | sed -E 's/.*src="([^"]+)"/\1/')"
    continue
  fi
  st=$(curl -s -m 10 -A "$UA" -e "http://jatrapala.com/" -o $TMP/m.txt -w "%{http_code}" "$src")
  video=$(timeout 25 ffprobe -v error -user_agent "$UA" -headers "Referer: http://jatrapala.com/"$'\r\n' -select_streams v:0 -show_entries stream=codec_name,profile,width,height -of csv=p=0 "$src" 2>/dev/null | head -1)
  ok=OK; [ "$st" != "200" ] && ok=FAIL; [ -z "$video" ] && ok="$ok-NOVIDEO"
  echo "$ok | $st | ${video:-none} | $name | $src"
done < $TMP/pages.txt
} 2>&1 | tee $OUT
echo
echo "Saved to $OUT  (share it: termux-share $OUT   or copy the lines above)"
rm -rf $TMP
