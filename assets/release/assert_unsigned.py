#!/usr/bin/env python3
"""Fail closed on signature carriers, malformed ZIP layout or non-APK inputs."""
import os, re, struct, sys, zipfile

def check(p):
    with zipfile.ZipFile(p) as z:
        names=z.namelist()
        if 'AndroidManifest.xml' not in names or not any(re.fullmatch(r'classes\d*\.dex',n) for n in names):
            raise ValueError('not an APK')
        if len(names)!=len(set(names)) or z.testzip() is not None:
            raise ValueError('duplicate entries or CRC mismatch')
        if any(re.fullmatch(r'META-INF/(?:[^/]+\.(?:SF|RSA|DSA|EC)|SIG-[^/]+)',n,re.I) for n in names):
            raise ValueError('JAR/v1 signature files present')
        with open(p,'rb') as f:
            size=os.fstat(f.fileno()).st_size
            base=max(0,size-65557);f.seek(base);tail=f.read()
            k=tail.rfind(b'PK\x05\x06')
            if k<0 or k+22>len(tail):raise ValueError('missing ZIP footer')
            disk,cd_disk,n1,n2,cd_size,cd,comment=struct.unpack_from('<HHHHIIH',tail,k+4)
            if disk or cd_disk or n1!=n2 or n2!=len(names) or cd+cd_size!=base+k or k+22+comment!=len(tail) or cd<24:
                raise ValueError('unsupported or inconsistent ZIP footer')
            f.seek(cd-16)
            if f.read(16)==b'APK Sig Block 42':raise ValueError('APK signing block present')
    if os.path.exists(p+'.idsig'):raise ValueError('detached v4 signature present')

if __name__=='__main__':
    if len(sys.argv)<2:sys.exit('Specify one or more APKs')
    for p in sys.argv[1:]:
        try:check(p)
        except (ValueError,zipfile.BadZipFile,OSError) as e:sys.exit(f'{p}: {e}')
        print(f'{p}: no APK signing block, v1 signature files, or v4 idsig')
