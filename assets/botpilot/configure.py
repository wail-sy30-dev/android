"""Compile-only pilot setup, on the disposable checked-out CI worktree."""
from pathlib import Path
import re, sys
root=Path(sys.argv[1]); project=root/'TMessagesProj_App/build.gradle'
s=project.read_text()
def one(pattern, repl, source):
    modified,count=re.subn(pattern,repl,source,flags=re.M)
    if count!=1: raise SystemExit(f'Unexpected fixture source layout: {pattern}')
    return modified
s=one(r'^([ \t]*defaultConfig\.applicationId\s*=\s*)"ua\.entaytion\.entinygram"[ \t]*$',r'\1"ua.entaytion.entinygram.botpilot"',s)
s=one(r'(?m)^(\s*debug\s*\{[^}]*?signingConfig) signingConfigs\.release\b',r'\1 null',s)
# No build-time Google project configuration or repository secrets.
for gradle in [root/'TMessagesProj/build.gradle',project]:
    text=(s if gradle==project else gradle.read_text())
    text=re.sub(r'^\s*apply plugin: [\'"]com\.google\.gms\.google-services[\'"]\s*$', '', text, flags=re.M)
    if re.search(r'^\s*id\s*["\']com\.google\.gms\.google-services',text,re.M):
        raise SystemExit('Review alternate Google plugin declaration')
    gradle.write_text(text)

# The pilot uses no production own-network URL. The dialog still
# needs a local entry point and fake-session UX before a physical test.
client = root/'TMessagesProj/src/inu/kotlin/desu/inugram/helpers/privatenet/PnClient.kt'
if not client.is_file():
    raise SystemExit('Confirm the linked fork source layout before enabling the pilot')
s = client.read_text()
a = s.index('    var serverUrl: String')
b = s.index('    private val s:', a)
s = s[:a] + '    var serverUrl: String\n        get() = DEFAULT_SERVER_URL\n        set(@Suppress("UNUSED_PARAMETER") value) {}\n\n' + s[b:]
s = one(r'^([ \t]*const val DEFAULT_SERVER_URL = )"[^"\n]+"$',r'\1"ws://127.0.0.1:8787/"',s)
# Write to the disposable checked-out copy only.
client.write_text(s)

# Apply high-priority debug manifest and runtime entry on the CI worktree only.
import shutil
fixture=Path(__file__).parent/'runtime'
module=root/'TMessagesProj_App'
debug=module/'src/debug'
entry=debug/'java/botpilot/smoke'
entry.mkdir(parents=True,exist_ok=True)
shutil.copyfile(fixture/'HostedBotSmokeActivity.java',entry/'HostedBotSmokeActivity.java')
shutil.copyfile(fixture/'smoke-manifest.xml',debug/'AndroidManifest.xml')
# The upstream app can redirect the debug manifest; override explicitly.
with project.open('a') as f:
    f.write("\nandroid.sourceSets.debug.manifest.srcFile('src/debug/AndroidManifest.xml')\n")
