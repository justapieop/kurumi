#!/usr/bin/env python3
"""Run the independent Flyway build using the repository's Gradle wrapper."""

import argparse
import os
from pathlib import Path
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--info", action="store_true", help="Show migration status without applying SQL")
    modes.add_argument("--baseline", action="store_true",
                       help="Adopt an existing Kurumi schema at version 0, then migrate")
    args = parser.parse_args()
    root = Path(__file__).resolve().parent.parent
    wrapper = root / ("gradlew.bat" if os.name == "nt" else "gradlew")
    task = "migrationInfo" if args.info else "baselineAndMigrate" if args.baseline else "migrate"
    command = [str(wrapper), "-p", "scripts", "--console=plain", task]
    if os.name != "nt" and not os.access(wrapper, os.X_OK):
        command.insert(0, "sh")
    return subprocess.call(command, cwd=root)


if __name__ == "__main__":
    raise SystemExit(main())
