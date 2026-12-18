import re, ssl, urllib.request, urllib.parse, os, json
ctx=ssl.create_default_context(); ctx.check_hostname=False; ctx.verify_mode=ssl.CERT_NONE
UA={'User-Agent':'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/120 Safari/537.36'}
def get(u,n=3000000):
    r=urllib.request.urlopen(urllib.request.Request(u,headers=UA),timeout=15,context=ctx); return r.read(n)
os.makedirs('out',exist_ok=True)
want={'radio-purbakantho':'https://cdn.onlineradiobox.com/img/l/7/90397.v6.png',
 'radio-vivid-voice':'https://cdn.onlineradiobox.com/img/l/9/128699.v2.png',
 'jago-fm':'https://static-media.streema.com/media/cache/de/28/de28d578dc3380d6283c5efc0252ec8a.jpg',
 'a2z-radio':'https://radio.dubbeh.net/logos/stations/5784/225cdc6f7a7a2254be8333a836e52c9ba1e990ca@224.webp'}
# The other three: looked up on Online Radio Box's Bangladesh pages by name.
names={'radio-bushra':'bushra','hemel-music':'hemel','radio-sondhi':'sondhi'}
for page in range(0,8):
    try: html=get('https://onlineradiobox.com/bd/'+('?p=%d'%page if page else '')).decode('utf-8','ignore')
    except Exception as e: print('page',page,e); continue
    for m in re.finditer(r'<a[^>]+href="(/bd/[^"/]+/)"[^>]*>.*?<img[^>]+src="([^"]+)"[^>]*alt="([^"]*)"',html,re.S):
        href,img,alt=m.groups()
        for f,w in names.items():
            if w in alt.lower() and f not in want:
                want[f]=urllib.parse.urljoin('https://onlineradiobox.com',img); print('found',f,alt,want[f])
for f,u in want.items():
    try:
        b=get(u); open('out/'+f+'.src','wb').write(b); print('ok',f,len(b),u)
    except Exception as e: print('fail',f,u,e)
import base64
for f in sorted(os.listdir('out')):
    print('B64', f, base64.b64encode(open('out/'+f,'rb').read()).decode())
