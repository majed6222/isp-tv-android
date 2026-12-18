import re, ssl, urllib.request, urllib.parse, subprocess, sys, json
ctx=ssl.create_default_context(); ctx.check_hostname=False; ctx.verify_mode=ssl.CERT_NONE
UA={'User-Agent':'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/120 Safari/537.36'}
def get(u,n=5000000):
    r=urllib.request.urlopen(urllib.request.Request(u,headers=UA),timeout=20,context=ctx); return r.read(n).decode('utf-8','ignore')
js=get('https://spicefmbd.com/_astro/ScheduleClient.TjPnm5An.js')
for m in re.finditer(r'.{0,200}(api|payload|\$\{|queryKey|fetch|axios|\.get\().{0,200}',js,re.I): print('SC',m.group(0).replace('\n',' ')[:420])
imps=re.findall(r'["\'](\./[^"\']+\.js)["\']',js); print('IMPORTS',imps)
for imp in imps:
    u=urllib.parse.urljoin('https://spicefmbd.com/_astro/',imp); t=get(u)
    for m in re.finditer(r'.{0,160}(payload\.spicefmbd|/api/).{0,200}',t): print('IMP',imp,m.group(0).replace('\n',' ')[:380])
for path in ['schedules','schedule','shows','programs','programmes','show-schedules','time-slots']:
    u='https://payload.spicefmbd.com/api/'+path+'?limit=200&depth=1'
    try: t=get(u); print('API',path,t[:12000])
    except Exception as e: print('APIERR',path,str(e)[:100])
print('==== BETAR PDF')
subprocess.run([sys.executable,'-m','pip','install','-q','pypdf'])
pdf='https://objectstorage.ap-dcc-gazipur-1.oraclecloud15.com/n/axvjbnqprylg/b/V2Ministry/o/office-betar/2026/8/e905fe42-9cb0-4307-b140-696e96c2f08b.pdf'
urllib.request.urlretrieve(pdf,'b.pdf')
from pypdf import PdfReader
r=PdfReader('b.pdf'); print('pages',len(r.pages))
for i,p in enumerate(r.pages[:10]):
    for line in (p.extract_text() or '').splitlines(): print('PDF',i,line[:200])
