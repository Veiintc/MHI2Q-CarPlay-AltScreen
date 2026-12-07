"""Decode the KeyPanel gesture metadata exported by the cursor diagnostic SD package."""

import argparse
from dataclasses import asdict, dataclass
from itertools import groupby
import json
from pathlib import Path
import re


GESTURES = ('unknown', 'tap', 'double_tap', 'release', 'press', 'drag', 'flick', 'rotate',
            'two_finger_press', 'two_finger_drag', 'two_finger_flick', 'zoom', 'right_click',
            'coordinates', 'raw2', 'raw2plus')
ROW = re.compile(r'\[P1002Cursor\] PAD_RAW pad=(\d+) gesture=(-?\d+) fingers=(\d+) palm=(true|false) '
                 r'x=(-?\d+) y=(-?\d+) p1=(-?\d+) p2=(-?\d+) panelTime=(-?\d+)\s*$')


@dataclass(frozen=True)
class Sample:
    x: int
    y: int
    param1: int
    param2: int
    panel_time: int


def decode(lines):
    rows = []
    malformed = 0
    for line in lines:
        match = ROW.search(line)
        if match:
            pad, gesture, fingers, palm, *sample = match.groups()
            rows.append(((int(pad), int(gesture), int(fingers), palm == 'true'), Sample(*map(int, sample))))
        elif '[P1002Cursor] PAD_RAW ' in line:
            malformed += 1

    runs = []
    for (pad, gesture, fingers, palm), items in groupby(rows, key=lambda row: row[0]):
        samples = [sample for _, sample in items]
        name = GESTURES[gesture] if 0 <= gesture < len(GESTURES) else 'unknown'
        runs.append({'pad': pad, 'gesture': gesture, 'gesture_name': name, 'fingers': fingers, 'palm': palm,
                     'samples': [asdict(sample) for sample in samples]})
    return {'records_decoded': len(rows), 'malformed_records': malformed,
            'multi_finger_observed': any(run['fingers'] > 1 and not run['palm'] for run in runs),
            'two_finger_drag_observed': any(run['gesture'] == 9 and not run['palm'] for run in runs),
            'zoom_observed': any(run['gesture'] == 11 and not run['palm'] for run in runs),
            'runs': runs}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('trace', type=Path)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    with args.trace.open(encoding='utf-8-sig', errors='replace') as source:
        report = decode(source)
    output = json.dumps(report, indent=2) + '\n'
    if args.output:
        args.output.write_text(output, encoding='utf-8')
    else:
        print(output, end='')
