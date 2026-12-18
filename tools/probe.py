import ssl, urllib.request, subprocess, sys, json, datetime
ctx=ssl.create_default_context(); ctx.check_hostname=False; ctx.verify_mode=ssl.CERT_NONE
UA={'User-Agent':'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/120 Safari/537.36'}
def get(u): return urllib.request.urlopen(urllib.request.Request(u,headers=UA),timeout=30,context=ctx).read().decode('utf-8','ignore')
d=json.loads(get('https://payload.spicefmbd.com/api/shows?limit=500&depth=1'))
print('TOTAL',d.get('totalDocs'),len(d['docs']))
def t(s): return (datetime.datetime.fromisoformat(s.replace('Z','+00:00'))+datetime.timedelta(hours=6)).strftime('%H:%M')
for x in d['docs']:
    rj=x['rj'].get('rjName','') if isinstance(x.get('rj'),dict) else ''
    print('SHOW',json.dumps([x.get('dayName'),t(x['startTime']),t(x['endTime']),x.get('showName'),rj,x.get('updatedAt','')[:10]],ensure_ascii=False))
print('==== BETAR PDF')
subprocess.run([sys.executable,'-m','pip','install','-q','--break-system-packages','pypdf'])
urllib.request.urlretrieve('https://objectstorage.ap-dcc-gazipur-1.oraclecloud15.com/n/axvjbnqprylg/b/V2Ministry/o/office-betar/2026/8/e905fe42-9cb0-4307-b140-696e96c2f08b.pdf','b.pdf')
from pypdf import PdfReader
r=PdfReader('b.pdf'); print('pages',len(r.pages))
for i,p in enumerate(r.pages[:10]):
    for line in (p.extract_text() or '').splitlines(): print('PDF',i,line[:200])
