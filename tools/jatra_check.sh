#!/data/data/com.termux/files/usr/bin/bash
# Jatrapala stream check, run in Termux on a phone on the Bangladesh network.
# Channels are numbered in the same order as the app's Jatrapala list (1, 2, 3 … as shown on the TV),
# so a number the TV shows can be matched with its result here.
# Use:  curl -sL https://raw.githubusercontent.com/majed6222/isp-tv-android/main/tools/jatra_check.sh | bash
{ command -v ffprobe && command -v curl; } >/dev/null 2>&1 || { echo "installing tools (first time only)…"; pkg install -y curl ffmpeg >/dev/null 2>&1; }
UA="Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
OUT=$HOME/jatra_report.txt
T=$(mktemp -d)
{
echo "Jatrapala check $(date '+%Y-%m-%d %H:%M')"
code=$(curl -s -m 20 -A "$UA" -o $T/list.html -w "%{http_code}" http://jatrapala.com/live-tv.html)
echo "list page: HTTP $code, $(wc -c < $T/list.html) bytes"
# Every link to a page directly inside /live-tv/, in page order, first time only (as the app reads it).
tr '\n' ' ' < $T/list.html | grep -oE 'href=["'"'"'][^"'"'"']*/live-tv/[^"'"'"'/]+\.html["'"'"']' \
  | sed -E 's/^href=.//; s/.$//' | awk '!seen[$0]++' \
  | grep -viE '/live-tv/(bangla|entertainment|general|indian-bangla|indian|movies|sports|news|kids|all)\.html$' > $T/pages.txt
echo "channels: $(wc -l < $T/pages.txt)"
echo "no | result | HTTP | video (codec,profile,level,w,h,field order,fps,pixels) | channel | stream"
n=0
while read -r page; do
  n=$((n+1))
  case $page in http*) ;; *) page="http://jatrapala.com$page";; esac
  slug=$(basename "$page" .html)
  curl -s -m 15 -A "$UA" "$page" -o $T/p.html
  src=$(grep -oE '"source"[[:space:]]*:[[:space:]]*"[^"]+"' $T/p.html | head -1 | sed -E 's/.*:[[:space:]]*"([^"]+)"/\1/; s#\\/#/#g; s#/ +#/#g')
  if [ -z "$src" ]; then echo "$n | NO-LINK | - | - | $slug | -"; continue; fi
  st=$(curl -s -m 10 -A "$UA" -e "http://jatrapala.com/" -o $T/m.txt -w "%{http_code}" "$src")
  video=$(timeout 25 ffprobe -v error -user_agent "$UA" -headers "Referer: http://jatrapala.com/"$'\r\n' -select_streams v:0 -show_entries stream=codec_name,profile,level,width,height,field_order,r_frame_rate,pix_fmt -of csv=p=0 "$src" 2>/dev/null | head -1)
  ok=OK; [ "$st" != "200" ] && ok=FAIL; [ -z "$video" ] && ok="$ok-NOVIDEO"
  echo "$n | $ok | $st | ${video:-none} | $slug | ${src%%\?*}"
done < $T/pages.txt
} 2>&1 | tee $OUT
echo
echo "Saved to $OUT  (share it: termux-share $OUT)"
rm -rf $T
