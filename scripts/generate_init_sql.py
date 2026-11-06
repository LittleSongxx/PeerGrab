#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Regenerate docker/init.sql from the Flyway V1 baseline.

The Docker MySQL entrypoint and the integration-test Docker stack use init.sql
to create the **base schema**. Flyway owns V1 as the immutable baseline and
V2+ as incremental changes. Keeping two copies is only safe if it is generated
and checked, so this script is the single writer of docker/init.sql.

Usage:
  python3 scripts/generate_init_sql.py           # write generated file
  python3 scripts/generate_init_sql.py --check   # fail if it drifted
"""
from __future__ import annotations

import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BASELINE = (
    ROOT
    / "peergrab-backend"
    / "peergrab-infrastructure"
    / "src"
    / "main"
    / "resources"
    / "db"
    / "migration"
    / "V1__baseline.sql"
)
TARGET = ROOT / "peergrab-backend" / "docker" / "init.sql"


def main() -> int:
    if not BASELINE.exists():
        print(f"missing baseline: {BASELINE}", file=sys.stderr)
        return 1
    expected = BASELINE.read_text(encoding="utf-8")
    if "--check" in sys.argv[1:]:
        actual = TARGET.read_text(encoding="utf-8") if TARGET.exists() else ""
        if actual != expected:
            print(
                "docker/init.sql is out of sync with Flyway V1 baseline; "
                "run: python3 scripts/generate_init_sql.py",
                file=sys.stderr,
            )
            return 1
        print(f"OK: {TARGET.relative_to(ROOT)} matches V1 baseline")
        return 0
    TARGET.parent.mkdir(parents=True, exist_ok=True)
    TARGET.write_text(expected, encoding="utf-8", newline="\n")
    print(f"wrote {TARGET.relative_to(ROOT)} from V1 baseline")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())