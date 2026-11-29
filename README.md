# ISP TV Android

Android TV and phone app for watching Jatrapala Live TV and a local ISP TV portal in a WebView.

**Designed and developed by Majed bin Mohsin.**

## Controls

| Action | Remote | Phone |
|---|---|---|
| Next / previous channel | CH+ / CH- or Up / Down | Swipe up / down |
| Channel list | Left | Tap, then the list button |
| Category in the list | Left / Right | Arrow buttons |
| Add or remove a favourite | Hold OK | Long press |
| Close the list / go Home | Back | Back |

Categories are guessed from channel names.

The Home screen shows the date, the Bengali date and season, and current weather from [Open-Meteo.com](https://open-meteo.com/) (CC BY 4.0, free for non-commercial use). The app does not ask for location permission. In automatic mode, ipwho.is estimates the place from the internet connection; selecting the weather box lets you pick a district instead, and then ipwho.is is not used.

## YouTube Live

The third source plays channels in YouTube's official embedded player. The list is read from [`app/src/main/assets/youtube.json`](app/src/main/assets/youtube.json) on the `main` branch, so a changed live link only needs an edit to that file, not a new APK. Each entry has a `group`, a `name` and a YouTube `url`.

The app opens on Home, including when you return to it. Choosing a source resumes its last channel.

Builds are automated with GitHub Actions and signed with a key stored in GitHub Secrets.
This is a prototype; test it on the target device.
