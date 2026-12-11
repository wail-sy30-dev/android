"""Synthetic UI smoke. Never print raw device logs, window dumps, or test data."""
import subprocess, time, xml.etree.ElementTree as ET

def adb(*args):
    return subprocess.run(['adb',*args],check=True,stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=20).stdout

def tree():
    adb('shell','uiautomator','dump','/sdcard/botpilot-smoke.xml')
    return list(ET.fromstring(adb('exec-out','cat','/sdcard/botpilot-smoke.xml')).iter('node'))

def wait(predicate, stage):
    for _ in range(9):
        try:
            if result:=predicate(tree()): return result
        except (ET.ParseError, subprocess.CalledProcessError, subprocess.TimeoutExpired): pass
        time.sleep(1)
    raise SystemExit('Failed assertion: '+stage)

def match(nodes,text,enabled=None):
    return next((n for n in nodes if text.casefold() in n.get('text','').casefold() and (enabled is None or n.get('enabled')==str(enabled).lower())),None)

def tap(n):
    import re
    x1,y1,x2,y2=map(int,re.findall(r'\d+',n.attrib['bounds']))
    adb('shell','input','tap',str((x1+x2)//2),str((y1+y2)//2))

if __name__=='__main__':
    pkg='ua.entaytion.entinygram.botpilot'
    adb('shell','am','start','-W','-n',pkg+'/botpilot.smoke.HostedBotSmokeActivity')
    wait(lambda n:match(n,'may keep copies') is not None and match(n,'Send',False) is not None,'disclosure shown before Start; Send disabled')
    tap(wait(lambda n:next((x for x in n if x.get('text','').casefold()=='start' and x.get('enabled')=='true'),None),'Start action'))
    tap(wait(lambda n:next((x for x in n if x.get('class')=='android.widget.EditText' and x.get('enabled')=='true'),None),'composer enabled after Start'))
    adb('shell','input','text','botpilot-smoke')
    adb('shell','input','keyevent','4')
    tap(wait(lambda n:match(n,'Send',True),'Send action'))
    wait(lambda n:sum(x.get('text')=='Echo: botpilot-smoke' for x in n)==1,'one synthetic reply visible')
    tap(wait(lambda n:next((x for x in n if x.get('text','').casefold()=='stop' and x.get('enabled')=='true'),None),'Stop action'))
    wait(lambda n:match(n,'Send',False) is not None and match(n,'Echo: botpilot-smoke') is None,'Stop disables send and clears visible reply')
    adb('shell','rm','-f','/sdcard/botpilot-smoke.xml')
    print('Synthetic Android UI smoke passed: disclosure, Start, one reply, Stop')
