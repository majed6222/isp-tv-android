import urllib.request, subprocess
urllib.request.urlretrieve('https://objectstorage.ap-dcc-gazipur-1.oraclecloud15.com/n/axvjbnqprylg/b/V2Ministry/o/office-betar/2026/8/e905fe42-9cb0-4307-b140-696e96c2f08b.pdf','b.pdf')
subprocess.run('sudo apt-get install -y -qq poppler-utils >/dev/null 2>&1',shell=True)
print('INFO',subprocess.run(['pdfinfo','b.pdf'],capture_output=True,text=True).stdout.replace('\n',' | '))
t=subprocess.run(['pdftotext','-layout','-l','6','b.pdf','-'],capture_output=True,text=True).stdout
for line in t.splitlines():
    if line.strip(): print('PDF',line[:220])
