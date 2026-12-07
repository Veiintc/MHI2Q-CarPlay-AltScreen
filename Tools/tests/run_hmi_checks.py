#!/usr/bin/env python3
"""Run the rebuilt vehicle JAR on JDK 8 for platform-independent Java checks."""
import argparse
import os
from pathlib import Path
import subprocess
import tempfile


def main():
    """Compile the host harness against CLI jar paths, then run; returns nothing."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', type=Path, required=True)
    parser.add_argument('--stock-jar', type=Path, required=True)
    parser.add_argument('--jdk8', type=Path, required=True)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    out = root/'outputs/v41-analysis/hmi-host'; out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='check-', dir=out) as work:
        classpath = os.pathsep.join(str(p.resolve()) for p in (args.jar, args.stock_jar))
        subprocess.run([str(args.jdk8/'bin/javac'), '-encoding', 'UTF-8', '-cp', classpath,
                        '-d', work, str(root/'Tools/tests/HmiPortTest.java')], check=True)
        subprocess.run([str(args.jdk8/'bin/java'), '-Xverify:all', '-cp', work+os.pathsep+classpath,
                        'com.luka.carplay.routeguidance.HmiPortTest', str(Path(work)/'state.conf')], check=True)


if __name__ == '__main__': main()
