"""Small adb + uiautomator driver (stdlib only)."""
import os, re, subprocess, sys, time, xml.etree.ElementTree as ET

OUT = 'out'
STEPS = []
_n = 0


def sh(*a, check=False, timeout=120):
    r = subprocess.run(['adb'] + list(a), capture_output=True, text=True, timeout=timeout)
    if check and r.returncode:
        raise RuntimeError(r.stderr)
    return r.stdout


def init(out):
    global OUT
    OUT = out
    os.makedirs(out, exist_ok=True)


def shot(name):
    global _n
    _n += 1
    fn = '%s/%02d-%s.png' % (OUT, _n, name)
    with open(fn, 'wb') as f:
        f.write(subprocess.run(['adb', 'exec-out', 'screencap', '-p'], capture_output=True).stdout)
    return fn


def dump():
    for _ in range(3):
        sh('shell', 'uiautomator', 'dump', '/sdcard/ui.xml')
        x = sh('exec-out', 'cat', '/sdcard/ui.xml')
        if '<hierarchy' in x:
            return x
        time.sleep(1)
    return ''


def nodes():
    x = dump()
    try:
        root = ET.fromstring(x)
    except Exception:
        return []
    out = []
    for n in root.iter('node'):
        b = re.findall(r'\d+', n.get('bounds', ''))
        if len(b) == 4:
            b = list(map(int, b))
            out.append({'text': n.get('text', ''), 'desc': n.get('content-desc', ''), 'id': n.get('resource-id', ''),
                        'cls': n.get('class', ''), 'clickable': n.get('clickable') == 'true',
                        'cx': (b[0] + b[2]) // 2, 'cy': (b[1] + b[3]) // 2, 'b': b})
    return out


def alltext():
    return [n['text'] or n['desc'] for n in nodes() if n['text'] or n['desc']]


def find(pat, ns=None):
    ns = ns if ns is not None else nodes()
    r = re.compile(pat, re.I)
    for n in ns:
        if r.search(n['text']) or r.search(n['desc']) or r.search(n['id']):
            return n
    return None


def tap(x, y):
    sh('shell', 'input', 'tap', str(x), str(y))


def tap_text(pat, wait=8):
    end = time.time() + wait
    while time.time() < end:
        n = find(pat)
        if n:
            tap(n['cx'], n['cy'])
            return True
        time.sleep(1)
    return False


def type_text(s):
    sh('shell', 'input', 'text', s.replace(' ', '%s'))


def key(k):
    sh('shell', 'input', 'keyevent', str(k))


def wait_text(pat, wait=20):
    end = time.time() + wait
    while time.time() < end:
        n = find(pat)
        if n:
            return n
        time.sleep(1)
    return None


def step(name, ok, note=''):
    STEPS.append((name, bool(ok), note))
    print('STEP %s: %s %s' % (name, 'PASS' if ok else 'FAIL', note), flush=True)


def report():
    with open(OUT + '/report.txt', 'w') as f:
        for n, ok, note in STEPS:
            f.write('%s\t%s\t%s\n' % ('PASS' if ok else 'FAIL', n, note))
    print('\n'.join('%s %s %s' % ('PASS' if o else 'FAIL', n, t) for n, o, t in STEPS))
