#!/usr/bin/env python3
"""Check that the Java excerpts in the guides are the real code.

Every ```java fence in docs/exNN_name.md must occur, line for line, in that example's sources, its
tests or handbook.common. Indentation, blank lines and comments are ignored (a guide may trim
comments); a line with "..." marks left-out code: the parts around it must occur in one file, in
this order. A fence that is not closed on its own line is reported too.

Usage: check_guides.py [ROOT]
Exit 0 if every excerpt matches, 1 otherwise.
"""
import re
import sys
from pathlib import Path

FENCE = re.compile(r"^```java\n(.*?)^```$", re.S | re.M)
OPENER = re.compile(r"^[ \t]*```+[ \t]*java\b", re.M)
# A string literal is kept (it may contain "//"); comments are dropped.
COMMENT = re.compile(r'("(?:\\.|[^"\\\n])*")|//[^\n]*|/\*.*?\*/', re.S)
GAP = re.compile(r"^\s*(?://\s*)?\.\.\.")


def code_lines(text):
    """The lines of Java text without comments, blank lines and indentation."""
    bare = COMMENT.sub(lambda m: m.group(1) or "", text)
    return [line for line in (re.sub(r"\s+", " ", raw).strip() for raw in bare.splitlines()) if line]


def segments(excerpt):
    """The runs of code lines between "..." lines."""
    parts = [[]]
    for line in excerpt.splitlines():
        if GAP.match(line):
            parts.append([])
        else:
            parts[-1].append(line)
    return [s for s in (code_lines("\n".join(p)) for p in parts) if s]


def sources(root, example):
    places = [f"src/main/java/handbook/{example}", f"src/test/java/handbook/{example}", "src/main/java/handbook/common"]
    for place in places:
        for path in sorted((root / place).rglob("*.java")):
            yield "\n" + "\n".join(code_lines(path.read_text(encoding="utf-8"))) + "\n"


def in_order(parts, text):
    """True if every part occurs in the text, each after the one before it."""
    at = 0
    for part in parts:
        block = "\n" + "\n".join(part) + "\n"
        at = text.find(block, at)
        if at < 0:
            return False
        at += len(block) - 1
    return True


def problems(root):
    found = []
    for guide in sorted((root / "docs").glob("ex[0-9][0-9]_*.md")):
        text = guide.read_text(encoding="utf-8")
        files = list(sources(root, guide.stem))
        fences = list(FENCE.finditer(text))
        openers = len(OPENER.findall(text))
        if openers != len(fences):
            found.append(f"{guide.name}: {openers} Java fences opened, {len(fences)} readable (fence lines must be bare)")
        for fence in fences:
            parts = segments(fence.group(1))
            if not any(in_order(parts, f) for f in files):
                line = text[: fence.start()].count("\n") + 1
                lost = next((p[0] for p in parts if not any(in_order([p], f) for f in files)), None)
                why = f"not in the code: {lost}" if lost else "its parts are not in one file in this order"
                found.append(f"{guide.name}:{line}: {why}")
    return found


if __name__ == "__main__":
    bad = problems(Path(sys.argv[1] if len(sys.argv) > 1 else "."))
    print("\n".join(bad) or "every guide excerpt matches the code")
    sys.exit(1 if bad else 0)
