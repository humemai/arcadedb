"""Reproduce the small results of the records from their inputs.

usage: uv run python tools/reproduce.py

1. The audit counts: runs `agent-audit-20261127/share.py` on the answers in `agent-audit-20261127/results/`
   and compares its output with the committed `share-run4.json`.
2. The model runs: every `SHA256SUMS` entry in `llm-fit-test-20261123/results/` whose file is stored here as
   `<name>.gz` must match the hash of the uncompressed bytes.
"""

import gzip
import hashlib
import json
import pathlib
import subprocess
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent


def audit():
    folder = ROOT / "agent-audit-20261127"
    with tempfile.TemporaryDirectory() as scratch:
        out = pathlib.Path(scratch) / "share.json"
        run = subprocess.run([sys.executable, str(folder / "share.py"), str(folder / "results"), str(out)], capture_output=True, text=True)
        if run.returncode:
            return [f"share.py failed: {run.stderr.strip()[-400:]}"]
        made = json.loads(out.read_text(encoding="utf-8"))
    kept = json.loads((folder / "results" / "share-run4.json").read_text(encoding="utf-8"))
    print(f"audit: {made['adapted']['total']} statements, {made['adapted']['counts'].get('same')} same in the adapted run")
    return [] if made == kept else ["share.py output differs from results/share-run4.json"]


def manifests():
    problems, checked = [], 0
    for sums in sorted((ROOT / "llm-fit-test-20261123" / "results").rglob("SHA256SUMS")):
        for line in sums.read_text(encoding="utf-8").splitlines():
            digest, name = line.split(None, 1)
            packed = sums.parent / (name.strip() + ".gz")
            if not packed.exists():
                continue
            checked += 1
            if hashlib.sha256(gzip.decompress(packed.read_bytes())).hexdigest() != digest:
                problems.append(f"{packed.relative_to(ROOT)}: hash differs from {sums.name}")
    print(f"model runs: {checked} files checked against their manifests")
    if not checked:
        problems.append("no manifest entry matched a stored file")
    return problems


def main():
    problems = audit() + manifests()
    for problem in problems:
        print(problem)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
