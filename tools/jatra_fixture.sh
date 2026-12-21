#!/bin/bash
# Saves a few real Jatrapala channel pages, for the parser's tests (app/src/test/resources/jatra/real-*.html).
# Run in Termux on a Bangladesh network:
#   curl -sL https://raw.githubusercontent.com/majed6222/isp-tv-android/main/tools/jatra_fixture.sh | bash
# The pages are saved in ~/jatra_fixtures; send the files to the developer to add them to the tests.
OUT=~/jatra_fixtures; mkdir -p "$OUT"
LIST=$(curl -sL --max-time 20 -e http://jatrapala.com/ http://jatrapala.com/live-tv.html)
SLUGS=$(echo "$LIST" | grep -oE '/live-tv/[a-z0-9-]+\.html' | sort -u | head -8 | sed 's#/live-tv/##; s#\.html##')
[ -z "$SLUGS" ] && { echo "The channel list could not be read."; exit 1; }
for s in $SLUGS; do
  curl -sL --max-time 20 -e http://jatrapala.com/ "http://jatrapala.com/live-tv/$s.html" > "$OUT/real-$s.html"
  echo "saved real-$s.html ($(wc -c < "$OUT/real-$s.html") bytes)"
done
echo "Done: $OUT"
