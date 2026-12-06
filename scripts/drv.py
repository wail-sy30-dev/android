import subprocess, re, time, sys, os, xml.etree.ElementTree as ET
PKG="ua.entaytion.entinygram"
NUM=os.environ.get("NUM","")
PIN=os.environ.get("PIN","")
CH=os.environ.get("CH","sham_vf")
os.makedirs("out",exist_ok=True)
def sh(c,t=60):
    return subprocess.run(c,shell=True,capture_output=True,text=True,timeout=t).stdout
n=[0]
def snap(tag):
    n[0]+=1
    i="%02d_%s"%(n[0],tag)
    subprocess.run("adb exec-out screencap -p > out/%s.png"%i,shell=True)
    sh("adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb pull /sdcard/u.xml out/%s.xml >/dev/null 2>&1"%i)
    try: return list(ET.parse("out/%s.xml"%i).getroot().iter("node"))
    except Exception: return []
def quick():
    try:
        if os.path.exists("/tmp/u.xml"): os.remove("/tmp/u.xml")
        sh("adb shell uiautomator dump /sdcard/u.xml >/dev/null 2>&1; adb pull /sdcard/u.xml /tmp/u.xml >/dev/null 2>&1")
        return list(ET.parse("/tmp/u.xml").getroot().iter("node"))
    except Exception: return []
def center(nd):
    m=re.findall(r"\d+",nd.get("bounds"))
    x1,y1,x2,y2=map(int,m); return (x1+x2)//2,(y1+y2)//2
def tap(nd):
    x,y=center(nd); sh("adb shell input tap %d %d"%(x,y))
def find(nodes,pat,attrs=("text","content-desc")):
    for nd in nodes:
        for a in attrs:
            if re.search(pat,nd.get(a) or "",re.I): return nd
def typ(s): sh("adb shell input text '%s'"%s)
def log(*a):
    print(*a,flush=True); open("out/drv.log","a").write(" ".join(map(str,a))+"\n")
sh("adb shell monkey -p %s -c android.intent.category.LAUNCHER 1"%PKG)
b=None
for k in range(40):
    time.sleep(3)
    nodes=quick() if k%5 else snap("launch")
    b=find(nodes,"Start Messaging|ابدأ")
    if b is not None: break
log("start btn",b is not None,len(nodes))
if b is not None: tap(b)
else: sh("adb shell input tap 160 560")
time.sleep(4)
for k in range(6):
    nodes=snap("perm%d"%k)
    p=find(nodes,"^(Continue|Deny|Don.t allow|Not now|Allow|While using|OK)$",("text",))
    if p is not None: log("perm",p.get("text")); tap(p); time.sleep(2)
    else: break
nodes=snap("phone")
eds=[x for x in nodes if "EditText" in (x.get("class") or "")]
log("edits",len(eds),[ (e.get("text"),e.get("resource-id")) for e in eds])
if NUM and len(eds)>=2:
    tap(eds[0]); sh("adb shell input keyevent KEYCODE_MOVE_END")
    for _ in range(6): sh("adb shell input keyevent KEYCODE_DEL")
    typ("98")
    tap(eds[1]); sh("adb shell input keyevent KEYCODE_MOVE_END")
    for _ in range(25): sh("adb shell input keyevent KEYCODE_DEL")
    typ(NUM[2:])
    ab=find(nodes,"Abu Othman server",("text",))
    log("abu checkbox",ab is not None)
    if ab is not None: tap(ab); time.sleep(1)
    time.sleep(1); nodes=snap("typed")
    d=find(nodes,"Done|التالي|Next|تم",("content-desc","text"))
    log("done btn",d is not None)
    if d is not None: tap(d)
    else: sh("adb shell input keyevent KEYCODE_ENTER")
    time.sleep(3); nodes=snap("afterdone")
    y=find(nodes,"^(Yes|OK|نعم|تأكيد)$",("text",))
    if y is not None: tap(y); time.sleep(2)
    code=None
    for k in range(12):
        nodes=snap("code%d"%k)
        pp=find(nodes,"^(Continue|Allow|While using|OK)$",("text",))
        if pp is not None: tap(pp); time.sleep(2); continue
        for nd in nodes:
            m=re.search(r"(?:Code|code|\u0627\u0644\u0631\u0645\u0632|\u0631\u0645\u0632)\D{0,6}(\d{5,6})",(nd.get("text") or "")+" "+(nd.get("content-desc") or ""))
            if m: code=m.group(1); break
        if code: break
        time.sleep(1)
    log("code found",bool(code))
    if code:
        typ(code); time.sleep(3)
        nodes=snap("aftercode")
        eds=[x for x in nodes if "EditText" in (x.get("class") or "")]
        log("edits after code",len(eds))
        if PIN and eds:
            tap(eds[-1]); typ(PIN); time.sleep(1)
            nodes=snap("pin")
            o=find(nodes,"^(OK|موافق|تأكيد|Continue|متابعة|Done)$",("text",))
            f2=find(nodes,"^(Done|Next)$",("content-desc",))
            if f2 is not None: tap(f2)
            else: sh("adb shell input tap 272 364")
            for w in (1,3,6,10):
                time.sleep(w); nodes=snap("pinwait%d"%w)
            nodes=snap("pin2")
            o=find(nodes,"^(OK|Continue)$",("text",))
            if o is not None: tap(o)
            for k in range(8):
                time.sleep(20); snap("home%d"%k)
if os.environ.get("DEEP","1")=="1":
    sh("adb shell am start -a android.intent.action.VIEW -d 'tg://resolve?domain=%s' %s"%(CH,PKG))
    for k,t in enumerate([3,3,5,10,20,30]):
        time.sleep(t); snap("chan%d"%k)
