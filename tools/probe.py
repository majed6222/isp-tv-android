import re, ssl, urllib.request, urllib.parse, json, subprocess, sys
ctx=ssl.create_default_context(); ctx.check_hostname=False; ctx.verify_mode=ssl.CERT_NONE
UA={'User-Agent':'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/120 Safari/537.36'}
def get(u,n=5000000,h=None):
    r=urllib.request.urlopen(urllib.request.Request(u,headers=h or UA),timeout=20,context=ctx); return r.read(n).decode('utf-8','ignore')
print('==== SPICE')
html=get('https://spicefmbd.com/')
scripts=[urllib.parse.urljoin('https://spicefmbd.com/',s) for s in re.findall(r'<script[^>]+src=["\']([^"\']+)',html)]
print('scripts',scripts)
inline=re.findall(r'<script[^>]*>(.*?)</script>',html,re.S)
for s in inline:
    for m in re.finditer(r'.{0,200}(schedul|api|fetch\(|axios|\.json|ajax).{0,300}',s,re.I|re.S): print('INLINE',m.group(0).replace('\n',' ')[:500])
urls=set()
for s in scripts:
    try: js=get(s)
    except Exception as e: print('fail',s,e); continue
    for m in re.finditer(r'["\'`]((?:https?:)?//[^"\'`\s]+|/[A-Za-z0-9_\-/.]*(?:api|schedul|show|program)[A-Za-z0-9_\-/.?=&]*)["\'`]',js,re.I):
        urls.add(m.group(1))
    for m in re.finditer(r'.{0,150}schedul.{0,250}',js,re.I): print('JS',s[-40:],m.group(0).replace('\n',' ')[:400])
print('URLS',sorted(urls)[:80])
for u in sorted(urls):
    if re.search(r'schedul|show|program',u,re.I):
        full=urllib.parse.urljoin('https://spicefmbd.com/',u if not u.startswith('//') else 'https:'+u)
        try: print('GOT',full,get(full)[:3000].replace('\n',' '))
        except Exception as e: print('ERR',full,e)
for guess in ['https://spicefmbd.com/api/schedules','https://spicefmbd.com/api/schedule','https://spicefmbd.com/api/shows','https://spicefmbd.com/schedules','https://spicefmbd.com/api/programs']:
    try: print('GUESS',guess,get(guess)[:2000].replace('\n',' '))
    except Exception as e: print('GUESSERR',guess,e)
print('==== BETAR PDF')
pdf='https://objectstorage.ap-dcc-gazipur-1.oraclecloud15.com/n/axvjbnqprylg/b/V2Ministry/o/office-betar/2026/8/e905fe42-9cb0-4307-b140-696e96c2f08b.pdf'
urllib.request.urlretrieve(pdf,'b.pdf')
subprocess.run(['pip','install','-q','pypdf'])
from pypdf import PdfReader
r=PdfReader('b.pdf'); print('pages',len(r.pages))
for i,p in enumerate(r.pages[:12]): print('PAGE',i,(p.extract_text() or '')[:3000].replace('\n',' | '))
