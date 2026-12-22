#!/bin/bash
# Automatic test of "সব চ্যানেল" on an emulator: watches, changes channels, opens the list, again and again,
# and writes down every time the app leaves the channel screen, crashes, or stops answering.
# Usage: stress_test.sh <name> <rounds>
# (Until 2.50 the name "সব চ্যানেল" went to the device unquoted: adb's shell split it at the space, the "all"
# flag was lost and the screen opened as a single server whose list could not be read. Earlier tests therefore
# pressed keys on an empty channel screen and never played a channel. The name is quoted for the device now.)
NAME=${1:-test}; ROUNDS=${2:-60}
PKG=com.isptv.launcher
OUT=out-$NAME; mkdir -p $OUT
REPORT=$OUT/report.txt; : > $REPORT
log() { echo "$*" | tee -a $REPORT; }
shot() { adb exec-out screencap -p > $OUT/$1.png 2>/dev/null; }
open_all() {
  adb shell am start -n $PKG/.LiveServerActivity \
    --es url https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/playlists.json \
    --es name "'সব চ্যানেল'" --ez all true 2>&1 | grep -iE "error|denial|exception" | tee -a $REPORT
}
on_screen() { adb shell dumpsys activity activities 2>/dev/null | grep -E "mResumedActivity|topResumedActivity" | grep -q LiveServerActivity; }
why() {
  { echo "--- why round $1: system events"; adb logcat -d -b events 2>/dev/null | grep -E "wm_finish_activity|wm_on_stop_called|wm_on_paused_called|wm_set_resumed_activity|am_crash|am_anr|am_kill" | tail -12
    echo "--- why round $1: app log"; adb logcat -d 2>/dev/null | grep -E "ISPTV-LIFE|ISPTV-CRASH|at com\.isptv|InputMethod.*show|AlertDialog" | tail -30; } | tee -a $REPORT
}
alive() { [ -n "$(adb shell pidof $PKG 2>/dev/null | tr -d '\r')" ]; }

adb logcat -G 16M >/dev/null 2>&1
adb logcat -c
# Playback lines are kept from the start in their own file (the main log can wrap in a long test).
adb logcat -v brief -s ISPTV-PLAY:I > $OUT/play.txt 2>/dev/null &
PLAYLOG=$!
adb shell am start -n $PKG/.MainActivity >/dev/null 2>&1; sleep 15
open_all
log "== $NAME: commit ${GITHUB_SHA:-unknown}, $(date -u '+%Y-%m-%d %H:%M UTC')"
log "== $NAME: opened সব চ্যানেল"
sleep 10
if ! on_screen; then log "!! TEST SETUP FAILED: the channel screen did not open, results would be meaningless"; adb shell dumpsys activity activities | grep -E "mResumedActivity|topResumedActivity" | tee -a $REPORT; shot 00-setup-failed; exit 2; fi
shot 01-opened
EXITS=0
check() {
  if ! alive; then EXITS=$((EXITS+1)); log "!! round $1 ($2): the app process is gone"; shot exit-$1; adb shell am start -n $PKG/.MainActivity >/dev/null 2>&1; sleep 8; open_all; sleep 20;
  elif ! on_screen; then EXITS=$((EXITS+1)); log "!! round $1 ($2): left the channel screen -> $(adb shell dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity' | head -1 | tr -d '\r')"; shot exit-$1; why $1; open_all; sleep 20; fi
}
# Watching one channel for 90 seconds.
for i in 1 2 3; do sleep 30; check 0 "watching"; done
shot 02-watched
# Network devices screen (2.51): opened once, given 90 seconds, then the channel screen again.
adb shell am start -n $PKG/.NetworkActivity >/dev/null 2>&1
sleep 90
shot network
NETLINE=$(adb logcat -d -s ISPTV-NET:I | grep "found" | tail -1 | sed 's/.*ISPTV-NET[^:]*: //')
if alive; then log "== $NAME: network screen: ${NETLINE:-no result line}"; else EXITS=$((EXITS+1)); log "!! network screen: the app process is gone"; adb shell am start -n $PKG/.MainActivity >/dev/null 2>&1; sleep 8; fi
open_all; sleep 20

# The phone's list is always open, where the arrow keys move in the list; its channel keys change the channel.
UP=KEYCODE_DPAD_UP; DOWN=KEYCODE_DPAD_DOWN
[ "$NAME" = "phone" ] && { UP=KEYCODE_CHANNEL_UP; DOWN=KEYCODE_CHANNEL_DOWN; }
for r in $(seq 1 $ROUNDS); do
  A=$((RANDOM % 6))
  # Phone layout: the list's remote-key path (3) lands on the search box and its dialog stays open, which only
  # a remote-less phone would never do; on the phone that round changes channel instead.
  [ "$NAME" = "phone" ] && [ $A -eq 3 ] && A=0
  case $A in
    0|1) adb shell input keyevent $UP; act="next channel"; sleep $((3 + RANDOM % 6)) ;;
    2)   adb shell input keyevent $DOWN; act="previous channel"; sleep $((3 + RANDOM % 6)) ;;
    3)   adb shell input keyevent KEYCODE_DPAD_LEFT; sleep 2; act="list"
         T0=$(date +%s%N); adb shell input keyevent KEYCODE_DPAD_DOWN; adb shell input keyevent KEYCODE_DPAD_DOWN; adb shell input keyevent KEYCODE_DPAD_DOWN
         adb shell input keyevent KEYCODE_DPAD_CENTER; T1=$(date +%s%N); act="list+open ($(( (T1-T0)/1000000 )) ms for keys)"; sleep 6 ;;
    4)   for k in 1 2 3 4 5; do adb shell input keyevent $UP; sleep 0.4; done; act="fast channel changes"; sleep 8 ;;
    5)   sleep 20; act="watching 20s" ;;
  esac
  check $r "$act"
  [ $((r % 15)) -eq 0 ] && shot round-$r
done
log "== $NAME: $ROUNDS rounds, $EXITS exits"

# VLC phase (test build only): the screen again with every stream sent to VLC, 20 rounds of channel changes,
# some fast; on the phone also turning the screen and leaving the app for a moment. Exits and VLC pictures counted.
VEXITS_BEFORE=$EXITS
adb shell am start -n $PKG/.LiveServerActivity \
  --es url https://raw.githubusercontent.com/majed6222/isp-tv-android/main/app/src/main/assets/playlists.json \
  --es name "'সব চ্যানেল'" --ez all true --ez forceVlc true >/dev/null 2>&1
sleep 25
for v in $(seq 1 20); do
  case $((RANDOM % 4)) in
    0) adb shell input keyevent KEYCODE_CHANNEL_UP; act="vlc next"; sleep $((4 + RANDOM % 6)) ;;
    1) for k in 1 2 3; do adb shell input keyevent KEYCODE_CHANNEL_UP; sleep 0.5; done; act="vlc fast changes"; sleep 6 ;;
    2) if [ "$NAME" = "phone" ]; then
         adb shell settings put system accelerometer_rotation 0; adb shell settings put system user_rotation 1; sleep 4
         adb shell settings put system user_rotation 0; act="vlc turn screen"; sleep 4
       else adb shell input keyevent KEYCODE_CHANNEL_DOWN; act="vlc previous"; sleep 6; fi ;;
    3) sleep 15; act="vlc watching 15s" ;;
  esac
  if ! alive; then EXITS=$((EXITS+1)); log "!! vlc round $v ($act): the app process is gone"; shot vlc-exit-$v; adb shell am start -n $PKG/.MainActivity >/dev/null 2>&1; sleep 8; fi
done
shot vlc-end
log "== $NAME: vlc phase: 20 rounds, $((EXITS - VEXITS_BEFORE)) exits"
adb logcat -d > $OUT/logcat.txt
# Playback (information only, the test does not fail on it: the emulator is outside Bangladesh, so many
# BDIX links cannot play there). Starts, first pictures and their time, "no picture", and whether the
# frame count kept growing while one channel was watched for 90 seconds at the start.
kill $PLAYLOG 2>/dev/null
P=$(grep "ISPTV-PLAY" $OUT/play.txt)
STARTS=$(echo "$P" | grep -c " start")
FIRST=$(echo "$P" | grep -c "first-frame")
NOPIC=$(echo "$P" | grep -c "no-picture")
MED=$(echo "$P" | grep -oE "first-frame [0-9]+" | awk '{print $2}' | sort -n | awk '{a[NR]=$1} END {if (NR) print a[int((NR+1)/2)]; else print "-"}')
GROW=$(echo "$P" | grep -oE "frames=[0-9]+" | head -9 | cut -d= -f2 | awk 'NR==1{f=$1} {l=$1} END {if (NR<2) print "no data"; else if (l>f) print "yes (" f " -> " l ")"; else print "no (" f " -> " l ")"}')
log "== $NAME: playback: $STARTS starts, $FIRST first pictures (median ${MED} ms), $NOPIC no-picture, frames growing in first watch: $GROW"
VSTARTS=$(grep -c "ISPTV-LIFE: VLC: " $OUT/logcat.txt)
VPIC=$(echo "$P" | grep -c "vlc-first-picture")
log "== $NAME: vlc: $VSTARTS starts, $VPIC with a displayed picture (counted from VLC's displayed pictures)"
grep -nE "FATAL EXCEPTION|ISPTV-CRASH|ANR in $PKG|Process: $PKG|am_crash|am_anr|Force finishing|beginning of crash" $OUT/logcat.txt | head -80 >> $REPORT
grep -nA25 -E "FATAL EXCEPTION|ISPTV-CRASH" $OUT/logcat.txt | head -200 > $OUT/errors.txt
echo "---- errors"; cat $OUT/errors.txt | head -120
cat $REPORT
