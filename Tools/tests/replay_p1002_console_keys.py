"""Replay both captured KeyPanel streams through the merged P1002 HMI on Windows."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile


ROOT = Path(__file__).resolve().parents[2]
FIXTURES = ROOT / 'outputs/p1002-console-keys-trace-20261204'
STOCK = ROOT / 'outputs/p1002-lsd-backup-20261122/lsd.jar'


def sampled_edges(captures, instance):
    next_start = 0
    rows = []
    for capture in captures:
        edges = [row[1:] for row in capture['events']
                 if row[0] == instance and row[2] == 1 and row[3] in (1, 3, 4, 15)
                 and row[4] in (0, 1) and row[6] == 1]
        if not edges:
            raise ValueError(f'No console edges for listener {instance}')
        origin = edges[0][0]
        for index, (trace_time, *fields) in enumerate(edges):
            timestamp = next_start + trace_time - origin
            row = [timestamp, *fields]
            if index == 0 and not capture['carplay_connected']:
                row.append('disconnected')
            rows.append('\t'.join(map(str, row)))
        next_start = timestamp + 3000
    if len(rows) != 22:
        raise ValueError(f'Expected 22 console edges for listener {instance}, got {len(rows)}')
    return '\n'.join(rows) + '\n'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('hmi_jar', type=Path)
    parser.add_argument('--jdk8', type=Path, required=True)
    args = parser.parse_args()
    captures = [json.loads((FIXTURES / f'keypanel-{name}.json').read_text(encoding='utf-8-sig'))
                for name in ('NAV-MAP', 'MEDIA-TEL-RADIO', 'DISCONNECTED')]
    jdk = args.jdk8 / 'bin'
    classpath = os.pathsep.join(map(str, (args.hmi_jar.resolve(), STOCK)))
    with tempfile.TemporaryDirectory(prefix='p1002-console-replay-') as temporary:
        work = Path(temporary)
        subprocess.run([jdk / 'javac.exe', '-XDignore.symbol.file', '-encoding', 'UTF-8',
                        '-cp', classpath, '-d', work, ROOT / 'Tools/tests/P1002PhysicalConsoleReplay.java'],
                       check=True)
        for instance in (1, 2):
            fixture = work / f'{instance}.tsv'
            fixture.write_text(sampled_edges(captures, instance), encoding='ascii')
            for mode in ('enabled', 'disabled'):
                print(f'DSI listener {instance} / {mode}', flush=True)
                subprocess.run([jdk / 'java.exe', '-Xverify:all', '-cp', str(work) + os.pathsep + classpath,
                                'de.audi.app.system.P1002PhysicalConsoleReplay', fixture, mode], check=True)


if __name__ == '__main__':
    main()
