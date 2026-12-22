# Jatrapala page fixtures

The `real-*.html` pages are real Jatrapala channel pages, saved on 22 December 2026 in Termux on a Bangladesh
network with `tools/jatra_fixture.sh`; their stream tokens were replaced by `TEST`. The other pages are **written by hand** to the shapes the parser must read. They are not copies of real
Jatrapala pages: the build machines (GitHub, outside Bangladesh) cannot open jatrapala.com.
To add real pages, run `tools/jatra_fixture.sh` in Termux on a Bangladesh network and commit the files it
saves here (names `real-*.html`); `StreamParserTest` reads every `real-*.html` it finds and checks that a
stream whose name matches the page is found.
