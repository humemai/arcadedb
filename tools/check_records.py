"""Static check of the research records: no secrets or private paths, and every script parses.

usage: uv run python tools/check_records.py

Checks every file tracked by git:
- no token, key, address, or home path that belongs to a person (patterns below);
- every .py file compiles, every .sh file passes `bash -n`, every .json and .jsonl file parses.
"""

import json
import pathlib
import re
import subprocess
import sys

FORBIDDEN = [
    ("GitHub token", r"gh[pousr]_[A-Za-z0-9]{20,}"),
    ("Hugging Face token", r"\bhf_[A-Za-z0-9]{20,}"),
    ("API key", r"\bsk-[A-Za-z0-9_-]{20,}"),
    ("personal address", r"@(gmail\.com|humem\.ai|stateloop\.ai)\b"),
    ("token file path", r"/\.tokens/"),
    ("home path", r"/home/[a-z][a-z0-9_-]*/"),
    ("key assignment", r"(?i)\b(anthropic|openai)_api_key\s*[=:]\s*\S{8,}"),
]


def tracked():
    out = subprocess.run(["git", "ls-files", "-z"], check=True, capture_output=True).stdout
    return [pathlib.Path(p) for p in out.decode().split("\0") if p]


def main():
    problems = []
    for path in tracked():
        if path.suffix in {".gz", ".png", ".jpg", ".jar", ".zip"}:
            continue
        data = path.read_bytes()
        try:
            text = data.decode("utf-8")
        except UnicodeDecodeError:
            problems.append(f"{path}: not UTF-8 text")
            continue
        for number, line in enumerate(text.splitlines(), 1):
            for label, pattern in FORBIDDEN:
                if re.search(pattern, line):
                    problems.append(f"{path}:{number}: {label}")
        if path.suffix == ".py":
            try:
                compile(text, str(path), "exec")
            except SyntaxError as error:
                problems.append(f"{path}: {error}")
        elif path.suffix == ".sh":
            if subprocess.run(["bash", "-n", str(path)], capture_output=True).returncode:
                problems.append(f"{path}: bash -n failed")
        elif path.suffix == ".json":
            try:
                json.loads(text)
            except ValueError as error:
                problems.append(f"{path}: {error}")
        elif path.suffix == ".jsonl":
            for number, line in enumerate(text.splitlines(), 1):
                if line.strip():
                    try:
                        json.loads(line)
                    except ValueError as error:
                        problems.append(f"{path}:{number}: {error}")
                        break
    for problem in problems:
        print(problem)
    print(f"{len(tracked())} files checked, {len(problems)} problems")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
