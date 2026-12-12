#!/usr/bin/env python3
"""Run Flyway with PostgreSQL credentials entered at the terminal for this run."""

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
    mode = "info" if args.info else "baseline" if args.baseline else "migrate"
    # Run outside Gradle so the migrator has its own terminal for the hidden password prompt.
    command = [str(wrapper), "-p", "scripts", "--console=plain", "--quiet", "installDist"]
    if os.name != "nt" and not os.access(wrapper, os.X_OK):
        command.insert(0, "sh")
    status = subprocess.call(command, cwd=root)
    if status:
        return status
    executable = "kurumi-migrations.bat" if os.name == "nt" else "kurumi-migrations"
    launcher = root / "scripts" / "build" / "install" / "kurumi-migrations" / "bin" / executable
    return subprocess.call([str(launcher), mode], cwd=root)


if __name__ == "__main__":
    raise SystemExit(main())
