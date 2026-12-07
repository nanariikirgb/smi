"""Publish only model JSON and PNG assets, under the immutable resource-pack digest."""
from pathlib import Path, PurePosixPath
from zipfile import ZipFile
import hashlib
import json
import sys

root = Path(__file__).resolve().parents[1]
out = root / "_site"
manifest = json.loads((out / "data/previews/manifest.json").read_text())
packs = [root / "data/resourcepack.zip"]
extra = root / "data/resourcepack-extra.zip"
if extra.exists():
    packs.append(extra)

def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as file:
        for block in iter(lambda: file.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()

hashes = [digest(p) for p in packs]
identity = hashes[0] if len(hashes) == 1 else hashlib.sha256(":".join(hashes).encode()).hexdigest()
if identity != manifest["digest"]:
    sys.exit("Resource-pack digest does not match generated previews")
target = out / "data/pack-assets" / identity
target.mkdir(parents=True, exist_ok=True)
files = set()
for path in packs:
    with ZipFile(path) as archive:
        for entry in archive.infolist():
            name = entry.filename
            parts = PurePosixPath(name).parts
            if entry.is_dir() or not name.startswith("assets/minecraft/") or not name.lower().endswith((".json", ".png")):
                continue
            if any(p in ("", ".", "..") for p in name.split("/")) or "\\" in name or name in files:
                sys.exit("Invalid or duplicate resource asset: " + name)
            dest = target.joinpath(*parts)
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(archive.read(entry))
            files.add(name)
(target / "index.json").write_text(json.dumps({"digest": identity, "files": sorted(files)}, separators=(",", ":")), encoding="utf-8")
print(f"Published {len(files)} individual model and texture assets")
