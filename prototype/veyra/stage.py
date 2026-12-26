"""Verify an official Veyra database edition and stage its four packs together."""

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import sys
import tempfile
from urllib.request import Request, urlopen
from zipfile import BadZipFile, ZipFile


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def obtain(asset, base, cache, download):
    path = cache / asset["file"]
    expected = asset["sha256"]
    if path.is_file():
        if digest(path) != expected:
            raise ValueError(f"SHA-256 mismatch: {path}")
        return path
    if not download:
        raise FileNotFoundError(path)

    cache.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=cache) as temporary:
        partial = Path(temporary) / path.name
        request = Request(base + path.name, headers={"User-Agent": "GameSub-TV"})
        with urlopen(request, timeout=45) as response, partial.open("wb") as target:
            shutil.copyfileobj(response, target, length=1024 * 1024)
        if digest(partial) != expected:
            raise ValueError(f"SHA-256 mismatch after download: {path.name}")
        os.replace(partial, path)
    return path


def merge_archive(archive, stage):
    with ZipFile(archive) as source:
        for member in source.infolist():
            name = PurePosixPath(member.filename)
            if len(name.parts) == 1 and name.suffix.lower() in (".md", ".txt"):
                continue
            if (not name.parts or name.parts[0] != "GameSub" or ".." in name.parts
                    or "\\" in member.filename or ":" in member.filename):
                raise ValueError(f"Unexpected archive path: {member.filename}")
            target = stage.joinpath(*name.parts)
            if member.is_dir():
                target.mkdir(parents=True, exist_ok=True)
                continue

            target.parent.mkdir(parents=True, exist_ok=True)
            with source.open(member) as entry:
                if target.exists():
                    incoming_hash = hashlib.file_digest(entry, "sha256").hexdigest()
                    if digest(target) != incoming_hash:
                        raise ValueError(f"Conflicting archive entries: {member.filename}")
                else:
                    with target.open("xb") as output:
                        shutil.copyfileobj(entry, output, length=1024 * 1024)


def stage_edition(archives, destination):
    destination = destination.resolve()
    destination.parent.mkdir(parents=True, exist_ok=True)
    if destination.exists():
        raise FileExistsError(destination)
    with tempfile.TemporaryDirectory(dir=destination.parent) as temporary:
        stage = Path(temporary) / "edition"
        for archive in archives:
            merge_archive(archive, stage)
        root = stage / "GameSub"
        manifest = root / "resources.json"
        if (root / "prepare-needed.txt").is_file():
            manifest = root / ".distribution" / "resources.json"
            if not (manifest.parent / "recipe.json").is_file():
                raise ValueError("Merged release is missing the restoration recipe")
        if not manifest.is_file():
            raise ValueError("Merged release is missing the resource manifest")
        for channel in ("radio", "music", "npc", "police"):
            if not (root / channel).is_dir():
                raise ValueError(f"Merged release is missing {channel}/")
        stage.rename(destination)


def main():
    here = Path(__file__).resolve().parent
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lock", type=Path, default=here / "2026.12.7.json")
    parser.add_argument("--cache", type=Path, required=True, help="Directory holding the release ZIPs")
    parser.add_argument("--download", action="store_true", help="Fetch missing official ZIPs")
    parser.add_argument("--stage", type=Path, help="New directory for the merged GameSub/ tree")
    args = parser.parse_args()

    try:
        lock = json.loads(args.lock.read_text(encoding="utf-8"))
        archives = []
        errors = []
        for channel, asset in lock["assets"].items():
            try:
                archive = obtain(asset, lock["download_base"], args.cache, args.download)
            except (OSError, ValueError) as exc:
                errors.append(f"{channel}: {exc}")
                continue
            print(f"{channel}: {archive.stat().st_size:,} bytes, SHA-256 OK", flush=True)
            archives.append(archive)
        if errors:
            raise ValueError("\n".join(errors))
        if args.stage:
            stage_edition(archives, args.stage)
            print(f"{lock['edition']}: staged at {args.stage.resolve() / 'GameSub'}")
    except (OSError, ValueError, BadZipFile) as exc:
        print(exc, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
