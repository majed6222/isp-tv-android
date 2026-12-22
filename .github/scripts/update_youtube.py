"""Replaces ended YouTube live links in youtube.json, using the official YouTube Data API.

An ended stream without a replacement gets an empty link, which hides it in the app.

The API key comes from the YOUTUBE_API_KEY repository secret and is sent in a header,
so it never appears in an address or a log.
"""
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

LIST_FILE = 'app/src/main/assets/youtube.json'
# search.list costs 100 quota units a call. The workflow checks every 10 minutes but allows two searches
# only once an hour (SEARCHES_PER_RUN=2 every 6th round, else 0): at most 48 a day.
# A run started by hand does more, to fill in newly added channels at once.
SEARCHES_PER_RUN = int(os.environ.get('SEARCHES_PER_RUN') or 2)
VIDEO_ID = re.compile(r'(?:youtube\.com/(?:live/|watch\?v=|embed/)|youtu\.be/)([A-Za-z0-9_-]{11})(?![A-Za-z0-9_-])')
# Titles that usually belong to a channel's round-the-clock stream, not a single programme.
MAIN_STREAM = ('live tv', 'tv live', 'লাইভ টিভি', 'টিভি লাইভ', 'টিভি সরাসরি', 'সরাসরি টিভি', '24/7')


def api(method, key, **params):
    address = 'https://www.googleapis.com/youtube/v3/' + method + '?' + urllib.parse.urlencode(params)
    request = urllib.request.Request(address, headers={'X-Goog-Api-Key': key})
    with urllib.request.urlopen(request, timeout=30) as answer:
        return json.load(answer)


def video_details(call, ids):
    found = {}
    for start in range(0, len(ids), 50):
        data = call('videos', part='snippet,status,liveStreamingDetails,contentDetails', id=','.join(ids[start:start + 50]))
        found.update({item['id']: item for item in data.get('items', [])})
    return found


# The country where the app is used. A video that YouTube blocks there shows "video unavailable".
COUNTRY = os.environ.get('VIEWER_COUNTRY') or 'BD'


def blocked_here(item):
    rule = item.get('contentDetails', {}).get('regionRestriction', {})
    if COUNTRY in rule.get('blocked', []):
        return True
    return 'allowed' in rule and COUNTRY not in rule['allowed']


def playable_live(item):
    return (item['snippet'].get('liveBroadcastContent') == 'live'
            and item.get('status', {}).get('embeddable', False) and not blocked_here(item))


def problem(item):
    """Says why a linked video is being replaced."""
    if not item:
        return 'video not found (removed or private)'
    state = item['snippet'].get('liveBroadcastContent')
    if state == 'upcoming':
        return 'video has not started yet'
    if state != 'live':
        return 'video is not live now'
    if blocked_here(item):
        return f'video is live, but YouTube blocks it in {COUNTRY}'
    return 'video is live, but its owner does not allow it to play in other apps'


def best(items, wanted=''):
    """Prefers the entry's own "match" words, then a main-stream title, then the longest running stream."""
    def order(item):
        title = item['snippet'].get('title', '').lower()
        started = item.get('liveStreamingDetails', {}).get('actualStartTime', '9999')
        return (not (wanted and wanted.lower() in title), not any(word in title for word in MAIN_STREAM), started)
    return sorted(items, key=order)[0]


def find_channels(entries, call):
    """Looks up the channelId of entries that were added with only a YouTube "handle"."""
    log = []
    for entry in entries:
        if entry.get('channelId') or not entry.get('handle'):
            continue
        try:
            items = call('channels', part='snippet', forHandle=entry['handle']).get('items', [])
        except urllib.error.HTTPError as error:
            log.append(f"channel lookup stopped: HTTP {error.code}")
            break
        if items:
            entry['channelId'] = items[0]['id']
            log.append(f"{entry['name']}: {entry['handle']} is channel: {items[0]['snippet'].get('title', '?')}")
        else:
            log.append(f"{entry['name']}: no channel has the handle {entry['handle']}")
    return log


def today():
    return time.strftime('%Y-%m-%d', time.gmtime())


def mark_live(entry):
    """The day the link was last seen live and playable here (the app shows how fresh the check is)."""
    entry['verified'] = today()
    entry.pop('offSince', None)


def fill_country(entries, call, log):
    """Country and language of each channel, from its own YouTube settings (1 quota unit per 50 channels).

    Looked up once: an entry that already has the "country" key keeps it, so it can also be set by hand.
    """
    wanted = [e for e in entries if 'country' not in e and str(e.get('channelId', '')).startswith('UC')]
    for start in range(0, len(wanted), 50):
        part = wanted[start:start + 50]
        try:
            data = call('channels', part='snippet', id=','.join(e['channelId'] for e in part))
        except urllib.error.HTTPError as error:
            log.append(f"country lookup stopped: HTTP {error.code}")
            return
        found = {item['id']: item.get('snippet', {}) for item in data.get('items', [])}
        for entry in part:
            snippet = found.get(entry['channelId'])
            if snippet is None:
                continue
            entry['country'] = snippet.get('country', '')
            entry['lang'] = (snippet.get('defaultLanguage') or '').split('-')[0]


def confidence(entry, snippet):
    """How sure it is that a new live stream is the channel's main broadcast (its channel is already checked).

    "high": the title has the entry's own "match" words, a main-stream word (24/7, live TV, …) or the channel's
    name; "low": only the channel matches (it may be a show, a match or a clip stream of the same channel).
    """
    title = snippet.get('title', '').lower()
    name_words = [w for w in re.split(r'[^a-z0-9]+', entry.get('name', '').lower()) if len(w) > 2 and w not in ('live', 'news')]
    wanted = entry.get('match', '').lower()
    if (wanted and wanted in title) or any(word in title for word in MAIN_STREAM) or \
            (name_words and all(w in title for w in name_words)):
        return 'high'
    return 'low'


def set_link(entry, chosen, log, how):
    entry['url'] = 'https://www.youtube.com/live/' + chosen['id']
    mark_live(entry)
    snippet = chosen['snippet']
    entry['matchConfidence'] = confidence(entry, snippet)
    log.append(f"{entry['name']}: new link {entry['url']} ({how}) | channel: {snippet.get('channelTitle', '?')}"
               f" | title: {snippet.get('title', '?')} | match: {entry['matchConfidence']}")


CANONICAL = re.compile(r'<link rel="canonical" href="https://www\.youtube\.com/watch\?v=([A-Za-z0-9_-]{11})"')
VIDEO_IN_PAGE = re.compile(r'"videoId":"([A-Za-z0-9_-]{11})"')


def channel_page(channel, tab):
    if not channel.startswith('UC'):
        return ''
    request = urllib.request.Request(
        f'https://www.youtube.com/channel/{channel}/{tab}',
        headers={'User-Agent': 'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) '
                               'Chrome/131.0 Safari/537.36',
                 'Accept-Language': 'en-US,en;q=0.8', 'Cookie': 'SOCS=CAI; CONSENT=YES+1'})
    try:
        with urllib.request.urlopen(request, timeout=20) as answer:
            return answer.read(3_000_000).decode('utf-8', 'replace')
    except Exception:
        return ''


def live_page(channel):
    """Videos that may be the channel's stream now, read from its own pages. Costs no quota.

    "/live" shows the stream a channel is running, if any; "/streams" lists its streams, a running
    one first, which also finds a 24/7 stream started long ago. Each video is still checked with
    the API before it is used.
    """
    found = []
    match = CANONICAL.search(channel_page(channel, 'live'))
    if match:
        found.append(match.group(1))
    for video in VIDEO_IN_PAGE.findall(channel_page(channel, 'streams')):
        if video not in found:
            found.append(video)
        if len(found) >= 12:
            break
    return found


def recent_live(call, entry, log):
    """Looks for a running live stream among a channel's latest videos (1 unit of quota per channel)."""
    channel = entry.get('channelId', '')
    if not channel.startswith('UC'):
        return None
    try:
        # A channel's "uploads" list has the same id with UU in place of UC.
        data = call('playlistItems', part='contentDetails', playlistId='UU' + channel[2:], maxResults=30)
        ids = [item['contentDetails']['videoId'] for item in data.get('items', [])]
        candidates = [item for item in video_details(call, ids).values()
                      if playable_live(item) and item['snippet']['channelId'] == channel] if ids else []
    except urllib.error.HTTPError as error:
        log.append(f"{entry['name']}: latest-videos check stopped: HTTP {error.code}")
        return None
    return best(candidates, entry.get('match', '')) if candidates else None


def update(entries, call, turn):
    """Changes entries in place. Returns messages for the log."""
    log = find_channels(entries, call)
    fill_country(entries, call, log)
    ids = {}
    for number, entry in enumerate(entries):
        match = VIDEO_ID.search(entry.get('url', ''))
        if match:
            ids[number] = match.group(1)
        elif not entry.get('url') and (entry.get('channelId') or entry.get('handle')):
            pass  # a new channel: its first live link is searched for below
        else:
            log.append(f"{entry.get('name')}: the link was not understood")
    details = video_details(call, sorted(set(ids.values()))) if ids else {}

    # New channels have no link yet.
    ended = [number for number, entry in enumerate(entries) if not entry.get('url') and entry.get('channelId')]
    for number, video in ids.items():
        entry, item = entries[number], details.get(video)
        if item:
            # The link in the file decides which channel is followed.
            entry['channelId'] = item['snippet']['channelId']
        if item and playable_live(item):
            mark_live(entry)
            continue
        log.append(f"{entry['name']}: {problem(item)}")
        if entry.get('channelId'):
            # The app hides an entry without a link, until a new live stream is found.
            entry['url'] = ''
            entry.setdefault('offSince', today())
            ended.append(number)
        else:
            log.append(f"{entry['name']}: video not found and its channel is unknown. Paste a current link once.")

    # First each channel's own "/live" page, which names the stream it is showing now. It costs no
    # quota, so every hidden channel is looked at on every run.
    if ended:
        shown = {number: live_page(entries[number].get('channelId', '')) for number in ended}
        found = sorted({video for videos in shown.values() for video in videos})
        checked = video_details(call, found) if found else {}
        still = []
        for number in ended:
            entry = entries[number]
            items = [checked[video] for video in shown[number] if video in checked
                     and checked[video]['snippet']['channelId'] == entry.get('channelId')]
            good = [item for item in items if playable_live(item)]
            if good:
                set_link(entry, best(good, entry.get('match', '')), log, 'from the channel\'s own pages')
            else:
                for item in items:
                    if item['snippet'].get('liveBroadcastContent') == 'live':
                        log.append(f"{entry['name']}: has a stream, but {problem(item)}")
                still.append(number)
        ended = still

    # Then the cheap way, for every ended channel at once: a live stream is also listed among the
    # channel's latest videos, which costs 1 unit of the daily quota instead of the 100 of a search.
    still = []
    for number in ended:
        entry = entries[number]
        chosen = recent_live(call, entry, log)
        if chosen:
            set_link(entry, chosen, log, 'from latest videos')
        else:
            still.append(number)
    ended = still

    # Take turns, so that a channel that stays off air does not use up every search.
    start = (turn * SEARCHES_PER_RUN) % len(ended) if ended else 0
    for number in (ended[start:] + ended[:start])[:SEARCHES_PER_RUN]:
        entry = entries[number]
        try:
            result = call('search', part='id', channelId=entry['channelId'], eventType='live',
                          type='video', videoEmbeddable='true', maxResults=10)
        except urllib.error.HTTPError as error:
            log.append(f"search stopped: HTTP {error.code} (daily limit or key problem)")
            break
        found = [item['id']['videoId'] for item in result.get('items', [])]
        candidates = [item for item in video_details(call, found).values()
                      if playable_live(item) and item['snippet']['channelId'] == entry['channelId']] if found else []
        if not candidates:
            off = entry.get('offSince', '')
            log.append(f"{entry['name']}: no live stream now, hidden in the app" + (f" (off air since {off})" if off else ''))
            continue
        set_link(entry, best(candidates, entry.get('match', '')), log, 'from search')
    return log


def write(path, entries):
    lines = [json.dumps(entry, ensure_ascii=False) for entry in entries]
    with open(path, 'w', encoding='utf-8') as file:
        file.write('[\n  ' + ',\n  '.join(lines) + '\n]\n')


def main():
    key = os.environ.get('YOUTUBE_API_KEY', '').strip()
    if not key:
        print('::warning::Add the YOUTUBE_API_KEY repository secret to update links automatically.')
        return 0
    return run_once(key)


def run_once(key):
    with open(LIST_FILE, encoding='utf-8') as file:
        entries = json.load(file)
    try:
        log = update(entries, lambda method, **params: api(method, key, **params), int(time.time() // 1800))
    except urllib.error.HTTPError as error:
        print(f'::error::YouTube API refused the request: HTTP {error.code}. Check the key and that the API is enabled.')
        return 1
    print('\n'.join(log) or 'All links are live.')
    write(LIST_FILE, entries)
    return 0


if __name__ == '__main__':
    sys.exit(main())
