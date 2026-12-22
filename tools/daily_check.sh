#!/bin/bash
# Daily check from inside Bangladesh (the GitHub machines cannot reach Jatrapala or BDIX servers).
# Runs the full network/server check and the Jatrapala channel check, and saves one dated report in
# Download/isptv_reports, where it can be sent to the developer. Nothing is uploaded anywhere.
#
# One-time setup in Termux:
#   pkg install termux-api ffmpeg            (and install the Termux:API app)
#   termux-setup-storage
#   curl -sL https://raw.githubusercontent.com/majed6222/isp-tv-android/main/tools/daily_check.sh -o ~/daily_check.sh
#   chmod +x ~/daily_check.sh
#   termux-job-scheduler --script ~/daily_check.sh --period-ms 86400000 --persisted true --network any
# Run it once by hand any time:  ~/daily_check.sh
DIR=~/storage/downloads/isptv_reports; mkdir -p "$DIR"
OUT="$DIR/isptv_$(date +%Y-%m-%d_%H%M).txt"
RAW=https://raw.githubusercontent.com/majed6222/isp-tv-android/main/tools
{
  echo "ISP TV daily check — $(date)"
  echo; echo "===== full_check ====="
  curl -sL --max-time 30 $RAW/full_check.sh | bash 2>&1
  echo; echo "===== jatra_check ====="
  curl -sL --max-time 30 $RAW/jatra_check.sh | bash 2>&1
} > "$OUT"
echo "Saved $OUT ($(wc -c < "$OUT") bytes)"
command -v termux-notification >/dev/null && termux-notification --title "ISP TV check" --content "Report saved: $(basename "$OUT")"
