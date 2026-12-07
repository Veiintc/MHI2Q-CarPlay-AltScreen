#!/usr/bin/env python3
"""Merge the review-only P1002 cursor classes into the existing HMI JAR."""
import argparse
import hashlib
import json
from pathlib import Path
import zipfile


def sha(path):
    """Hash one file. Parameters: path. Returns: SHA-256 text."""
    return hashlib.sha256(path.read_bytes()).hexdigest()


def class_major(data):
    """Read JVM class major version. Parameters: class bytes. Returns: major integer."""
    if data[:4] != b'\xca\xfe\xba\xbe':
        raise ValueError('not a class file')
    return int.from_bytes(data[6:8], 'big')


def merge(base, review, output):
    """Merge disjoint class sets with deterministic ZIP entries.

    Parameters: base existing HMI JAR, review P1002 binding JAR, new output path.
    Returns: evidence report dictionary.
    """
    base, review, output = [Path(p).resolve() for p in (base, review, output)]
    if output.exists():
        raise ValueError('output must be new')
    with zipfile.ZipFile(base) as first, zipfile.ZipFile(review) as second:
        if first.testzip() is not None or second.testzip() is not None:
            raise ValueError('input ZIP CRC failure')
        base_files = {i.filename: first.read(i) for i in first.infolist() if not i.is_dir()}
        review_files = {i.filename: second.read(i) for i in second.infolist() if not i.is_dir()}
    collisions = sorted(set(base_files) & set(review_files))
    if collisions:
        raise ValueError('review classes collide with HMI classes: ' + ','.join(collisions))
    review_classes = sorted(name for name in review_files if name.endswith('.class'))
    receipt_path = review.parent / 'build-report.json'
    receipt = json.loads(receipt_path.read_text())
    if receipt.get('jar_sha256') != sha(review) or receipt.get('installable') is not False:
        raise ValueError('binding review receipt missing/mismatched')
    if 'menu_hmi_sha256' in receipt and receipt['menu_hmi_sha256'] != sha(base):
        raise ValueError('the cursor binding requires the Settings JAR it was compiled against')
    oem = {'de/audi/kbd/hmi/KeyInputListener.class',
           'de/audi/app/terminalmode/dsi/carplay/DSICarplaySafeProxy.class',
           'de/audi/tghu/terminalmode/hmi/evohigh/TerminalModeScreenBag1.class',
           'de/audi/kbd/dsi/KbdHandler.class', 'de/audi/kbd/dsi/KbdListener.class',
           'de/audi/kbd/hmi/KeyBoardManagerImpl.class'}
    legacy_version = {'de/audi/kbd/dsi/KbdListener.class': 49}
    expected_additions = set()
    schema = receipt['schema']
    if schema in ('p1002-cursor-binding-review-v2', 'p1002-cursor-binding-review-v3',
                  'p1002-cursor-binding-review-v4'):
        oem.remove('de/audi/kbd/dsi/KbdListener.class')
        oem.add('de/esolutions/fw/comm/dsi/keypanel/impl/DSIKeyPanelReplyService.class')
        legacy_version = {}
        if schema in ('p1002-cursor-binding-review-v3', 'p1002-cursor-binding-review-v4'):
            expected_additions.add('com/veintc/carplay/touchcursor/P1002InputSource$Source.class')
        if schema == 'p1002-cursor-binding-review-v4':
            expected_additions.add('com/veintc/carplay/touchcursor/PinchTransport.class')
    elif schema != 'p1002-cursor-binding-review-v1':
        raise ValueError('unknown cursor binding receipt')
    if (len(review_classes) != 17 + len(expected_additions) or set(receipt['oem_classes']) != oem
            or not (oem | expected_additions).issubset(review_classes)
            or any(name not in oem and not name.startswith('com/veintc/carplay/touchcursor/') for name in review_classes)
            or any(class_major(review_files[name]) != legacy_version.get(name, 46) for name in review_classes)):
        raise ValueError('review class inventory/version changed')
    merged = dict(base_files)
    merged.update({name: review_files[name] for name in review_classes})
    output.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(output, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for name, data in sorted(merged.items()):
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o100644 << 16
            archive.writestr(info, data)
    with zipfile.ZipFile(output) as checked:
        if checked.testzip() is not None:
            raise ValueError('merged ZIP CRC failure')
    report = {
        'schema': 'p1002-cursor-hmi-merge-review-v1',
        'base_sha256': sha(base), 'review_sha256': sha(review), 'merged_sha256': sha(output),
        'base_class_count': sum(name.endswith('.class') for name in base_files),
        'review_class_count': len(review_classes),
        'merged_class_count': sum(name.endswith('.class') for name in merged),
        'collisions': collisions, 'review_classes': review_classes,
        'runtime_classes_major_46': all(not name.endswith('.class') or name in legacy_version
                                        or class_major(data) == 46 for name, data in merged.items()),
        'all_classes_major_46': all(not name.endswith('.class') or class_major(data) == 46
                                    for name, data in merged.items()),
        'oem_class_majors': {name: class_major(review_files[name]) for name in sorted(oem)},
        'review_build_receipt_sha256': sha(receipt_path),
        'oem_declarations_preserved_by_review': receipt['oem_declarations_preserved'],
        'altscreen_mechanism_changed': False,
        'native_eal_rendering_tested': False, 'vehicle_tested': False, 'installable': False,
        'output_bytes': output.stat().st_size,
    }
    (output.with_suffix('.merge.json')).write_text(json.dumps(report, indent=2) + '\n')
    return report


def main():
    """Parse merge paths. Parameters: CLI. Returns: none."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--base', type=Path, required=True)
    parser.add_argument('--review', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    report = merge(args.base, args.review, args.output)
    print(json.dumps({key: report[key] for key in ('merged_sha256', 'merged_class_count', 'installable')}))


if __name__ == '__main__':
    main()
