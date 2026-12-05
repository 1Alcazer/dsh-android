#!/usr/bin/env python3
"""
Pack the patched @deepseek-ai/dsh@0.2.3-alpha.3 engine into deterministic
Android APK assets:
  - android/app/src/main/assets/dsh-engine.tar.gz
  - android/app/src/main/assets/dsh-engine.manifest.json
Preserves all relative pnpm symlinks cleanly without dereferencing.
"""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import tarfile

ROOT = Path(__file__).resolve().parent.parent
STAGE = ROOT / "stage-dsh"
ASSETS = ROOT / "android" / "app" / "src" / "main" / "assets"
OUT_TAR_GZ = ASSETS / "dsh-engine.tar.gz"
OUT_MANIFEST = ASSETS / "dsh-engine.manifest.json"


def read_dsh_version() -> tuple[str, str]:
    dsh_pkg = next(STAGE.glob("node_modules/.pnpm/@deepseek-ai+dsh@*/node_modules/@deepseek-ai/dsh/package.json"))
    data = json.loads(dsh_pkg.read_text(encoding="utf-8"))
    cordis_pkg = next(STAGE.glob("node_modules/.pnpm/@deepseek-ai+cordis@*/node_modules/@deepseek-ai/cordis/package.json"))
    cdata = json.loads(cordis_pkg.read_text(encoding="utf-8"))
    return data["version"], cdata["version"]


def pack() -> None:
    ASSETS.mkdir(parents=True, exist_ok=True)
    tmp_out = OUT_TAR_GZ.with_suffix(".tar.gz.tmp")
    entries = 0
    symlinks = 0
    total_raw_bytes = 0

    def filter_info(ti: tarfile.TarInfo) -> tarfile.TarInfo:
        nonlocal entries, symlinks, total_raw_bytes
        entries += 1
        if ti.issym():
            symlinks += 1
        elif ti.isreg():
            total_raw_bytes += ti.size
        # Normalize ownership/mtime for reproducible builds while keeping exec bit
        ti.uid = 0
        ti.gid = 0
        ti.uname = ""
        ti.gname = ""
        ti.mtime = 1764900000
        if ti.issym() or ti.isdir():
            ti.mode = 0o755
        elif ti.mode & 0o111:
            ti.mode = 0o755
        else:
            ti.mode = 0o644
        return ti

    # Walk sorted paths deterministically without following symlinks
    all_paths: list[Path] = []
    for dirpath, dirnames, filenames in os.walk(STAGE, followlinks=False):
        dirnames.sort()
        filenames.sort()
        dp = Path(dirpath)
        for d in dirnames:
            p = dp / d
            # os.walk puts symlinked dirs in dirnames if followlinks=False ONLY sometimes; keep clean check
            all_paths.append(p)
        for f in filenames:
            all_paths.append(dp / f)

    with tarfile.open(tmp_out, mode="w:gz", compresslevel=6, format=tarfile.PAX_FORMAT) as tf:
        for p in all_paths:
            rel = p.relative_to(STAGE).as_posix()
            ti = tf.gettarinfo(str(p), arcname=rel)
            ti = filter_info(ti)
            if ti.isreg():
                with open(p, "rb") as fh:
                    tf.addfile(ti, fh)
            else:
                tf.addfile(ti)

    os.replace(tmp_out, OUT_TAR_GZ)

    sha = hashlib.sha256()
    with open(OUT_TAR_GZ, "rb") as fh:
        while chunk := fh.read(1024 * 1024):
            sha.update(chunk)
    digest = sha.hexdigest()
    gz_size = OUT_TAR_GZ.stat().st_size

    dsh_ver, cordis_ver = read_dsh_version()
    manifest = {
        "schema": 2,
        "upstream": "deepseek-ai/deepseek-harness",
        "version": dsh_ver,
        "cordisVersion": cordis_ver,
        "arch": "arm64-v8a",
        "nodeVersion": "26.14.0",
        "entry": "node_modules/@deepseek-ai/dsh/lib/bin.js",
        "sha256": digest,
        "archiveBytes": gz_size,
        "unpackedBytes": total_raw_bytes,
        "entries": entries,
        "symlinks": symlinks,
    }
    OUT_MANIFEST.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(manifest, indent=2))


if __name__ == "__main__":
    pack()
