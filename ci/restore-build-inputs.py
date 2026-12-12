#!/usr/bin/env python3
"""Restore only the independently reviewed upstream build dependencies."""
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import sys
import tarfile

lock = json.loads(Path('ci/upstream-build-inputs.json').read_text())
archive, wrapper = map(Path, sys.argv[1:])
def sha_file(path):
    digest = hashlib.sha256()
    with path.open('rb') as fh:
        for block in iter(lambda: fh.read(1024 * 1024), b''):
            digest.update(block)
    return digest.hexdigest()
if sha_file(archive) != lock['upstream_archive_sha256'] or sha_file(wrapper) != lock['gradle_wrapper_sha256']:
    raise SystemExit('Upstream archive or Gradle wrapper checksum mismatch')
expected = dict(lock['inputs'])
for name in expected:
    if name != 'TMessagesProj/libs/libgsaverification-client.aar' and not re.fullmatch(r'TMessagesProj/jni/prebuild/lib/(?:arm64-v8a|armeabi-v7a)/lib[a-zA-Z0-9_-]+\.a', name):
        raise SystemExit('Out-of-scope build input path')
with tarfile.open(archive) as z:
    for member in z:
        parts = PurePosixPath(member.name).parts
        if not parts or parts[0] != lock['archive_root']:
            continue
        name = '/'.join(parts[1:])
        if name not in expected:
            continue
        if not member.isfile() or member.size > 80 * 1024 * 1024:
            raise SystemExit('Unexpected build input type or size')
        blob = z.extractfile(member).read()
        if hashlib.sha256(blob).hexdigest() != expected.pop(name):
            raise SystemExit('Upstream build input checksum mismatch')
        target = Path(name)
        target.parent.mkdir(parents=True, exist_ok=True)
        with target.open('xb') as f:
            f.write(blob)
if expected:
    raise SystemExit('Missing pinned upstream build dependencies')
with Path('gradle/wrapper/gradle-wrapper.jar').open('xb') as f:
    f.write(wrapper.read_bytes())
print('Verified and restored 35 pinned upstream build dependencies and the Gradle wrapper')
