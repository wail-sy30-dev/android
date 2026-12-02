import sys, time, subprocess
sys.path.insert(0, 'tools/emu')
import drv

apk, out = sys.argv[1], sys.argv[2]
drv.init(out)
PKG = None
r = drv.sh('install', '-r', '-t', apk, timeout=300)
drv.step('install', 'Success' in r, r.strip()[:120])
pk = subprocess.run(['bash', '-c', "aapt2 dump packagename %s 2>/dev/null || true" % apk], capture_output=True, text=True).stdout.strip()
pkgs = drv.sh('shell', 'pm', 'list', 'packages').split()
cand = [p.split(':')[1] for p in pkgs if 'telegram' in p or 'inu' in p or 'entiny' in p]
print('packages', cand)
PKG = cand[0] if cand else None
drv.step('package', PKG is not None, str(cand))
drv.sh('shell', 'monkey', '-p', PKG, '-c', 'android.intent.category.LAUNCHER', '1')
time.sleep(8)
drv.shot('launch')
open(out + '/ui-launch.xml', 'w').write(drv.dump())
drv.step('texts', True, repr(drv.alltext()[:30]))
drv.sh('logcat', '-d', '-t', '300')
open(out + '/logcat.txt', 'w').write(drv.sh('logcat', '-d'))
drv.report()
