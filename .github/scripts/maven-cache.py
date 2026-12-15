"""Sanitize the job's Maven repository and measure net new released payloads."""

import json
import os
from pathlib import Path
import shutil
import sys
import time


def release_inventory(repository):
    """Keep immutable files attributed exclusively to a remote Maven repository."""
    repository.mkdir(parents=True, exist_ok=True)
    inventory = {}
    for directory, folders, files in os.walk(repository, topdown=True, followlinks=False):
        root = Path(directory)
        for name in folders[:]:
            path = root / name
            if path.is_symlink():
                path.unlink()
            elif name.upper().endswith("-SNAPSHOT"):
                shutil.rmtree(path)
            else:
                continue
            folders.remove(name)

        tracking = root / "_remote.repositories"
        sources = {}
        if "_remote.repositories" in files and not tracking.is_symlink():
            for line in tracking.read_text(encoding="utf-8", errors="replace").splitlines():
                if not line or line.startswith("#") or ">" not in line:
                    continue
                name, _, entry = line.partition(">")
                source, sep, _ = entry.partition("=")
                if sep:
                    sources.setdefault(name, set()).add(source)

        kept = set()
        for name in files:
            if name == tracking.name:
                continue
            path = root / name
            provenance = sources.get(name, set())
            transient = name.startswith("maven-metadata") or name.endswith(
                (".lastUpdated", ".part", ".lock", ".tmp", ".error", ".in-progress")
            )
            if provenance and "" not in provenance and not transient and not path.is_symlink():
                if path.stat().st_size > 0:
                    inventory[path.relative_to(repository).as_posix()] = path.stat().st_size
                    kept.add(name)
                    continue
            path.unlink()

        if tracking.is_symlink():
            tracking.unlink()
        if kept:
            tracking.write_text(
                "".join(f"{name}>{source}=\n" for name in sorted(kept) for source in sorted(sources[name])),
                encoding="utf-8",
            )
        else:
            tracking.unlink(missing_ok=True)
    return inventory


def main():
    phase, scope, matched = sys.argv[1:]
    repository = Path.home() / ".m2" / "repository"
    if repository.is_symlink():
        raise SystemExit("Refusing to cache a symlinked Maven repository")
    state_file = Path(os.environ["RUNNER_TEMP"]) / f"maven-cache-{scope}.json"
    current = release_inventory(repository)
    now = time.monotonic()
    if phase == "restore":
        state_file.write_text(json.dumps({"files": current, "start": now, "key": matched}))
        print(f"Maven cache {scope}: {'warm' if matched else 'cold'} ({len(current)} restored released files)")
        return
    if phase != "save":
        raise SystemExit("expected restore or save")
    state = json.loads(state_file.read_text())
    added = {name: size for name, size in current.items() if state["files"].get(name) != size}
    changed = bool(current) and (not state["key"] or current != state["files"])
    with open(os.environ["GITHUB_OUTPUT"], "a") as output:
        print(f"changed={str(changed).lower()}", file=output)
    result = (
        f"Maven cache {scope}: {'warm' if state['key'] else 'cold'}; "
        f"job work {now - state['start']:.1f}s; new/changed released files {len(added)}, "
        f"payload {sum(added.values())} bytes; cache updated {str(changed).lower()}."
    )
    print(result)
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as summary:
        print(result + " Payload excludes HTTP overhead, retries, metadata and local builds.", file=summary)


if __name__ == "__main__":
    main()
