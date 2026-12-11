#!/usr/bin/env python3
"""Extract unchanged static helper/function bodies from a selected termux.c."""

from __future__ import annotations

import pathlib
import re
import sys


FUNCTIONS = ("throw_runtime_exception", "create_subprocess")


def extract_function(source: str, name: str) -> str:
    match = re.search(rf"\bstatic\s+int\s+{re.escape(name)}\s*\(", source)
    if match is None:
        raise ValueError(f"missing static int {name}(...) definition")
    opening = source.find("{", match.end())
    if opening < 0:
        raise ValueError(f"missing body for {name}")

    depth = 0
    index = opening
    state = "code"
    quote = ""
    while index < len(source):
        char = source[index]
        nxt = source[index + 1] if index + 1 < len(source) else ""
        if state == "code":
            if char == "/" and nxt == "/":
                state = "line-comment"
                index += 2
                continue
            if char == "/" and nxt == "*":
                state = "block-comment"
                index += 2
                continue
            if char in ('"', "'"):
                quote = char
                state = "quoted"
            elif char == "{":
                depth += 1
            elif char == "}":
                depth -= 1
                if depth == 0:
                    return source[match.start() : index + 1]
        elif state == "line-comment":
            if char == "\n":
                state = "code"
        elif state == "block-comment":
            if char == "*" and nxt == "/":
                state = "code"
                index += 2
                continue
        elif state == "quoted":
            if char == "\\":
                index += 2
                continue
            if char == quote:
                state = "code"
        index += 1

    raise ValueError(f"unterminated body for {name}")


def main() -> int:
    if len(sys.argv) != 3:
        print(f"usage: {sys.argv[0]} SOURCE_C OUTPUT_INC", file=sys.stderr)
        return 64
    source_path = pathlib.Path(sys.argv[1])
    output_path = pathlib.Path(sys.argv[2])
    source = source_path.read_text(encoding="utf-8")
    extracted = [extract_function(source, name) for name in FUNCTIONS]
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text("\n\n".join(extracted) + "\n", encoding="utf-8")
    print(f"EXTRACTED functions={','.join(FUNCTIONS)} from={source_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
