#!/usr/bin/env python3
"""Repairs lines that were UTF-8, mis-decoded as Windows-1253 and saved again as UTF-8.
Usage: python tools/fix_mojibake.py [root]          (dry run)
       python tools/fix_mojibake.py [root] --write
Lines it cannot repair losslessly are left untouched and listed."""
import pathlib
import sys

EXT = {".java", ".py", ".ts", ".tsx", ".yml", ".yaml", ".json", ".sql", ".js", ".md"}
SKIP = {"node_modules", ".git", "target", "dist", "floci_data", ".venv", "migration"}


def fix(line: str) -> str:
    if line.isascii():
        return line
    try:
        return line.encode("cp1253").decode("utf-8")
    except (UnicodeEncodeError, UnicodeDecodeError):
        return line


def main():
    root = pathlib.Path(next((a for a in sys.argv[1:] if not a.startswith("--")), "."))
    write = "--write" in sys.argv
    for p in root.rglob("*"):
        if not p.is_file() or p.suffix not in EXT or SKIP & set(p.parts):
            continue
        try:
            lines = p.read_text(encoding="utf-8").splitlines(keepends=True)
        except UnicodeDecodeError:
            continue
        out, changed, stuck = [], 0, []
        for n, line in enumerate(lines, 1):
            new = fix(line)
            changed += new != line
            if new == line and not line.isascii():
                stuck.append(n)
            out.append(new)
        if changed:
            print(f"{p}: {changed} line(s) repaired" + (f", still non-ASCII at {stuck[:8]}" if stuck else ""))
            if write:
                p.write_text("".join(out), encoding="utf-8")


if __name__ == "__main__":
    main()
