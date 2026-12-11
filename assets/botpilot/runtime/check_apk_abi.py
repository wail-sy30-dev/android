"""Fail early unless every packaged native library has the expected emulator ABI."""
import argparse
from pathlib import PurePosixPath
from zipfile import ZipFile

def inspect_apk(path, expected):
    machine={'x86_64':62,'arm64-v8a':183}[expected]
    with ZipFile(path) as apk:
        libraries=[]
        for name in apk.namelist():
            parts=PurePosixPath(name).parts
            if len(parts)!=3 or parts[0]!='lib' or not parts[-1].endswith('.so'): continue
            if parts[1]!=expected: raise ValueError('Unexpected library ABI directory')
            with apk.open(name) as lib: header=lib.read(20)
            if len(header)!=20 or header[:6]!=b'\x7fELF\x02\x01' or int.from_bytes(header[18:20],'little')!=machine:
                raise ValueError('Library ELF machine does not match its ABI directory')
            libraries.append(parts[-1])
        if not libraries or not any(n.startswith('libtmessages') for n in libraries): raise ValueError('No Telegram native library')
        return len(libraries)

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('apk');p.add_argument('expected',choices=['x86_64','arm64-v8a']);a=p.parse_args()
    print(f'ABI assertions passed: {inspect_apk(a.apk,a.expected)} native libraries')
