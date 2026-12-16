"""Builds a small programme guide ("এখন চলছে") for the app from public XMLTV guides.

The sources are large (tens of MB), so only the hours around now are kept, in a compact JSON:
  {"made": unix seconds,
   "list": [[[start minute, length in minutes, title], ...], ...],   one entry per channel
   "names": {normalised channel name: list index},
   "ids": {XMLTV channel id: list index}}
Start minutes are unix time / 60. The app matches its channels by tvg-id, or else by name.
"""
import datetime
import gzip
import json
import re
import sys
import time
import urllib.request
import xml.etree.ElementTree as ET

SOURCES = [
    # Rokon IPTV's guide: Indian, Bangladeshi, UK and sports channels.
    'https://rokon-iptv.pages.dev/epg.xml.gz',
]
BEFORE_HOURS = 3
AFTER_HOURS = 48


def normalise(name):
    """"T Sports HD (4)" and "T SPORTS" both become "tsports"; the app does the same."""
    name = re.sub(r'\(.*?\)|\[.*?\]', ' ', name.lower())
    short = re.sub(r'\b(hd|fhd|uhd|sd|4k|hevc|live|tv|channel|india|in|bd|uk|usa?)\b', ' ', name)
    short = re.sub(r'[^0-9a-z]+', '', short)
    # Too little left ("Channel i" would become "i"): only the spaces and signs go.
    return short if len(short) >= 3 else re.sub(r'[^0-9a-z]+', '', name)
    return re.sub(r'[^0-9a-zঀ-৿]+', '', name)


def when(text):
    stamp = datetime.datetime.strptime(text.strip()[:14], '%Y%m%d%H%M%S')
    zone = text.strip()[14:].strip() or '+0000'
    sign = -1 if zone.startswith('-') else 1
    offset = sign * (int(zone[1:3]) * 60 + int(zone[3:5]))
    return int((stamp - datetime.datetime(1970, 1, 1)).total_seconds() // 60) - offset


def fetch(address):
    request = urllib.request.Request(address, headers={'User-Agent': 'Mozilla/5.0'})
    data = urllib.request.urlopen(request, timeout=120).read()
    return gzip.decompress(data) if data[:2] == b'\x1f\x8b' else data


def main(out_path):
    now = int(time.time() // 60)
    first, last = now - BEFORE_HOURS * 60, now + AFTER_HOURS * 60
    programmes, names = {}, {}
    for address in SOURCES:
        try:
            root = ET.fromstring(fetch(address))
        except Exception as error:
            print(f'{address}: not read ({error})')
            continue
        for channel in root.iter('channel'):
            cid = channel.get('id', '')
            names.setdefault(cid, set()).update(
                normalise(item.text or '') for item in channel.iter('display-name'))
        count = 0
        for item in root.iter('programme'):
            try:
                start, stop = when(item.get('start', '')), when(item.get('stop', ''))
            except ValueError:
                continue
            if stop <= first or start >= last or stop <= start:
                continue
            title = (item.findtext('title') or '').strip()
            if title:
                programmes.setdefault(item.get('channel', ''), {})[start] = [start, stop - start, title[:80]]
                count += 1
        print(f'{address}: {count} programmes kept')
    out = {'made': int(time.time()), 'list': [], 'names': {}, 'ids': {}}
    for cid, items in programmes.items():
        index = len(out['list'])
        out['list'].append([items[key] for key in sorted(items)])
        out['ids'][cid] = index
        for name in names.get(cid, set()) | {normalise(cid.split('.')[0])}:
            if name and name not in out['names']:
                out['names'][name] = index
    data = json.dumps(out, ensure_ascii=False, separators=(',', ':')).encode('utf-8')
    with open(out_path, 'wb') as file:
        file.write(gzip.compress(data, 9))
    print(f"{len(out['list'])} channels, {len(data) // 1024} KB, {len(gzip.compress(data, 9)) // 1024} KB packed")
    return 0 if out['list'] else 1


if __name__ == '__main__':
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else 'epg.json.gz'))
