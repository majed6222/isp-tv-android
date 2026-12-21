# ISP TV Android

Android TV and phone app for watching Jatrapala Live TV and a local ISP TV portal in a WebView.

**Designed and developed by Majed bin Mohsin.**

## Controls

| Action | Remote | Phone |
|---|---|---|
| Next / previous channel | CH+ / CH- or Up / Down | Swipe up / down |
| Channel list | Left | Tap, then the list button |
| Refresh Jatrapala or Local ISP TV | Right | Tap, then ⟳ |
| Brightness (Jatrapala and Local ISP TV) | Hold OK, then Up / Down | Swipe up / down in the left quarter |
| Category in the list | Left / Right | Arrow buttons |
| Add or remove a favourite | Hold OK | Long press |
| Close the list / go Home | Back | Back |

Categories are guessed from channel names.

On a TV the brightness control dims the picture inside the app; it cannot make the picture brighter than the TV's own setting. On a phone it changes the screen brightness for this app only.

The Home screen shows the date, the Bengali date and season, and current weather from [Open-Meteo.com](https://open-meteo.com/) (CC BY 4.0, free for non-commercial use). The app does not ask for location permission. In automatic mode, ipwho.is estimates the place from the internet connection; selecting the weather box lets you pick a district instead, and then ipwho.is is not used.

## BDIX live TV servers

Below the three main cards, Home lists BDIX live TV servers that answer on the Wi-Fi or LAN network the device is on, so each network shows its own servers. The app asks a fixed list of public candidate addresses ([`app/src/main/assets/bdix_live.txt`](app/src/main/assets/bdix_live.txt), taken from the public lists in the isp-nuvio project), once each, and keeps those whose answer looks like a live TV list (an `.m3u` playlist or an `/api/channels` list). It also looks for servers itself: the device's own local network blocks (up to 12 /24 blocks, 10 web ports such as 80, 8080, 8096) and, on a network seen for the first time or with a wide scan, nearby blocks of the ISP's own address range (up to 16 /24 blocks, 4 ports: 80, 8080, 8000, 8096). Block counts, ports and the time limit (60 seconds by default) come from `config.json` (`scan.localBlocks`, `scan.ispBlocks`, `scan.ports`, `scan.publicPorts`, `scan.seconds`). It never scans the whole ISP range or all ports, and never logs in anywhere. Local ISP TV, Jatrapala and YouTube Live stay on Home on every network.

- The scan runs when Home opens on a new network, when the last scan is older than 15 minutes, or with the "আবার স্ক্যান" card. An earlier result of the same network shows at once.
- Servers with a readable channel list open in a channel list and a video page (Up / Down or CH+ / CH- change channel, Left opens the list). Other servers open their own page.
- Streams the Android WebView cannot play (for example raw `.ts` streams) show "এই চ্যানেলটি এই অ্যাপে চলছে না".
- The candidate list is also read from GitHub, so addresses can be added without a new APK.

## YouTube Live

The third source plays channels in YouTube's official embedded player. The list is read from [`app/src/main/assets/youtube.json`](app/src/main/assets/youtube.json) on the `main` branch, so a changed live link only needs an edit to that file, not a new APK. Each entry has a `group`, a `name` and a YouTube `url`.

The "Update YouTube live links" workflow checks the links about every 30 minutes and replaces ended ones with the same channel's current live stream, using the YouTube Data API. An ended stream with no replacement gets an empty `url`, so the app hides that channel until a new live stream is found. It needs a repository secret named `YOUTUBE_API_KEY`. A new channel can be added with an empty `url` and either its `channelId` or its `handle` (such as `@dwnews`); the app shows it once a live link has been found. A run started by hand searches up to 25 channels. The workflow records each `channelId` by itself; an optional `match` field (words from the title) chooses between several live streams. GitHub can delay scheduled runs, and disables them in a public repository after 60 days without activity.

The app opens on Home, including when you return to it. Choosing a source resumes its last channel.

Builds are automated with GitHub Actions and signed with a key stored in GitHub Secrets.
This is a prototype; test it on the target device.
