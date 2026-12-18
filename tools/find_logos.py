import json, re, urllib.request, urllib.parse, ssl, sys
ctx = ssl.create_default_context(); ctx.check_hostname=False; ctx.verify_mode=ssl.CERT_NONE
UA={'User-Agent':'Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36'}
def get(u, n=600000, t=10):
    r=urllib.request.urlopen(urllib.request.Request(u,headers=UA),timeout=t,context=ctx)
    return r.status, r.headers.get('Content-Type',''), r.read(n), r.geturl()
def good_image(u):
    try:
        s,ct,b,_=get(u,400000)
        if s!=200 or len(b)<800: return False
        if 'svg' in ct or b'<svg' in b[:400]: return False
        return 'image' in ct or b[:4]==b'\x89PNG' or b[:2]==b'\xff\xd8' or b[:4]==b'RIFF'
    except Exception: return False
def text_of(html):
    html=re.sub(r'(?is)<(script|style|noscript)[^>]*>.*?</\1>',' ',html)
    t=re.sub(r'(?s)<[^>]+>',' ',html); t=re.sub(r'&nbsp;|&amp;',' ',t)
    return re.sub(r'\s+',' ',t).strip()
def from_home(home):
    try:
        s,ct,b,final=get(home,800000); html=b.decode('utf-8','ignore')
    except Exception: return None
    cands=[]
    for pat in [r'<meta[^>]+property=["\']og:image["\'][^>]+content=["\']([^"\']+)', r'<meta[^>]+content=["\']([^"\']+)["\'][^>]+property=["\']og:image',
                r'<link[^>]+rel=["\'][^"\']*apple-touch-icon[^"\']*["\'][^>]+href=["\']([^"\']+)',
                r'<img[^>]+(?:class|id|alt)=["\'][^"\']*logo[^"\']*["\'][^>]+src=["\']([^"\']+)',
                r'<img[^>]+src=["\']([^"\']*logo[^"\']+)', r'<link[^>]+rel=["\'][^"\']*icon[^"\']*["\'][^>]+href=["\']([^"\']+)']:
        for m in re.finditer(pat,html,re.I): cands.append(urllib.parse.urljoin(final,m.group(1)))
    for c in cands:
        if good_image(c): return c
    return None
st=json.load(urllib.request.urlopen(urllib.request.Request("https://de1.api.radio-browser.info/json/stations/bycountrycodeexact/BD?hidebroken=true&order=votes&reverse=true",headers=UA),timeout=20))
extra=[("Dhaka FM","https://dhakafm904.com"),("Spice FM","https://spicefmbd.com"),("Radio Foorti","https://www.radiofoorti.fm"),
       ("Radio Today","https://www.radiotodaybd.fm"),("ABC Radio","https://abcradiobd.fm"),("Bangladesh Betar","https://betar.gov.bd"),
       ("Jago FM","https://jagofm.com"),("Radio Bhumi","https://radiobhumi.fm"),("Peoples Radio","https://peoplesradio.fm"),("Radio Shadhin","https://radioshadhin.fm"),
       ("Radio Dhoni","https://radiodhoni.fm"),("Radio Aamar","https://radioaamar.com"),("Radio Next","https://radionext.fm"),("Radio Capital","https://radiocapital.fm")]
out=[]
for x in st:
    name=x['name'].strip(); fav=x.get('favicon') or ''; home=x.get('homepage') or ''
    ok = bool(fav) and good_image(fav)
    found = fav if ok else (from_home(home) if home else None)
    out.append({'name':name,'favicon':fav,'fav_ok':ok,'home':home,'found':found})
    print(json.dumps(out[-1],ensure_ascii=False)); sys.stdout.flush()
KEY=re.compile(r'schedule|program|programme|shows?\b|অনুষ্ঠান|সূচি|line-?up', re.I)
homes={}
for o in out:
    h=o['home']
    if h: homes.setdefault(urllib.parse.urlparse(h).netloc,(o['name'],h))
for name,h in extra: homes.setdefault(urllib.parse.urlparse(h).netloc,(name,h))
for host,(name,home) in homes.items():
    try:
        s,ct,b,final=get(home,800000); html=b.decode('utf-8','ignore')
    except Exception as e:
        print(json.dumps({'sched_site':name,'home':home,'error':str(e)[:80]},ensure_ascii=False)); continue
    logo=from_home(home)
    links=[]
    for m in re.finditer(r'<a[^>]+href=["\']([^"\'#]+)["\'][^>]*>(.*?)</a>',html,re.I|re.S):
        href,label=m.group(1),text_of(m.group(2))
        if KEY.search(href) or KEY.search(label):
            u=urllib.parse.urljoin(final,href)
            if urllib.parse.urlparse(u).netloc==urllib.parse.urlparse(final).netloc and u not in links: links.append(u)
    print(json.dumps({'sched_site':name,'home':home,'logo':logo,'links':links[:12]},ensure_ascii=False)); sys.stdout.flush()
    for u in links[:4]:
        try:
            s,ct,b,_=get(u,800000); t=text_of(b.decode('utf-8','ignore'))
            print(json.dumps({'sched_page':name,'url':u,'text':t[:5000]},ensure_ascii=False)); sys.stdout.flush()
        except Exception: pass
