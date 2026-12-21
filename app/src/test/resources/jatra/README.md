# Jatrapala page fixtures

These pages are **written by hand** to the shapes the parser must read. They are not copies of real
Jatrapala pages: the build machines (GitHub, outside Bangladesh) cannot open jatrapala.com.
To add real pages, run `tools/jatra_fixture.sh` in Termux on a Bangladesh network and commit the files it
saves here (names `real-*.html`); `StreamParserTest` reads every `real-*.html` it finds and checks that a
stream whose name matches the page is found.
