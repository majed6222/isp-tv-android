import re, ssl, urllib.request, urllib.parse, subprocess, sys, html as H
ctx=ssl.create_default_context(); ctx.check_hostname=False; ctx.verify_mode=ssl.CERT_NONE
UA={'User-Agent':'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/120 Safari/537.36'}
def get(u,n=5000000):
    r=urllib.request.urlopen(urllib.request.Request(u,headers=UA),timeout=20,context=ctx); return r.read(n).decode('utf-8','ignore')
print('==== SPICE')
page=get('https://spicefmbd.com/')
for m in re.finditer(r'<astro-island([^>]*)>',page):
    a=m.group(1)
    cu=re.search(r'component-url="([^"]+)"',a); pr=re.search(r'props="([^"]*)"',a)
    print('ISLAND',cu and cu.group(1),'PROPS',pr and H.unescape(pr.group(1))[:1500])
comps=set(re.findall(r'(?:component|renderer)-url="([^"]+)"',page))|set(re.findall(r'["\'](/_astro/[^"\']+\.js)["\']',page))
seen=set(); queue=list(comps)
while queue:
    c=queue.pop(); 
    if c in seen or len(seen)>40: continue
    seen.add(c); u=urllib.parse.urljoin('https://spicefmbd.com/',c)
    try: js=get(u)
    except Exception as e: print('fail',u,e); continue
    for imp in re.findall(r'["\'](\./[^"\']+\.js|/_astro/[^"\']+\.js)["\']',js): queue.append(urllib.parse.urljoin(u,imp))
    for m in re.finditer(r'["\'`](https?://[^"\'`\s]{6,200})["\'`]',js):
        if 'react' not in m.group(1) and 'w3.org' not in m.group(1): print('URL',c[-40:],m.group(1))
    for m in re.finditer(r'.{0,120}(fetch\(|schedul).{0,250}',js,re.I): print('JS',c[-40:],m.group(0).replace('\n',' ')[:380])
print('==== BETAR PDF')
pdf='https://objectstorage.ap-dcc-gazipur-1.oraclecloud15.com/n/axvjbnqprylg/b/V2Ministry/o/office-betar/2026/8/e905fe42-9cb0-4307-b140-696e96c2f08b.pdf'
urllib.request.urlretrieve(pdf,'b.pdf')
out=subprocess.run(['pdftotext','-layout','b.pdf','-'],capture_output=True,text=True)
print('pdftotext rc',out.returncode,out.stderr[:200])
t=out.stdout
print('PDFLEN',len(t))
for i,line in enumerate(t.splitlines()[:250]):
    if line.strip(): print('PDF',line[:220])
