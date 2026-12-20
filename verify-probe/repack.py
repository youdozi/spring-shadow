"""Verify rebuilt entries and restore the original Maven archive layout."""
import base64
from hashlib import sha256
import json
from pathlib import Path
import sys
from zipfile import ZipFile
import zlib

recipe = json.loads(Path(sys.argv[1]).read_text())
rebuilt = Path(sys.argv[2])
destination = Path(sys.argv[3])
archive = bytearray()
with ZipFile(rebuilt) as jar:
    assert sorted(jar.namelist()) == sorted(entry["name"] for entry in recipe["entries"])
    for entry in recipe["entries"]:
        payload = jar.read(entry["name"])
        assert sha256(payload).hexdigest() == entry["sha256"], entry["name"]
        archive.extend(base64.b64decode(entry["header"]))
        if entry["method"] == 8:
            compressor = zlib.compressobj(6, zlib.DEFLATED, -15)
            archive.extend(compressor.compress(payload) + compressor.flush())
        else:
            assert entry["method"] == 0
            archive.extend(payload)
        archive.extend(base64.b64decode(entry["trailer"]))
archive.extend(base64.b64decode(recipe["central_directory"]))
digest = sha256(archive).hexdigest()
assert digest == recipe["sha256"], (digest, recipe["sha256"])
destination.write_bytes(archive)
print(f"Verified exact input {destination.name} SHA-256 {digest}")
