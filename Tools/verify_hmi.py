#!/usr/bin/env python3
"""Check class versions and Java member descriptors against a reference JAR."""
import argparse
import hashlib
import json
import re
from pathlib import Path
import struct
import zipfile


def class_api(data):
    """Parse JVM class bytes. Returns hierarchy and all nonsynthetic member signatures."""
    pos = 0

    def read(fmt):
        """Read a fixed struct at the cursor. Returns tuple and advances the cursor."""
        nonlocal pos
        result = struct.unpack_from(fmt, data, pos)
        pos += struct.calcsize(fmt)
        return result

    magic, minor, major, count = read('>IHHH')
    assert magic == 0xcafebabe
    cp = [None] * count
    class_indexes = []
    i = 1
    while i < count:
        tag, = read('>B')
        if tag == 1:
            length, = read('>H')
            cp[i] = data[pos:pos+length].decode('utf-8', errors='replace'); pos += length
        elif tag in (7, 8, 16, 19, 20):
            cp[i] = read('>H')[0]
            if tag == 7: class_indexes.append(i)
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18): read('>I')
        elif tag in (5, 6): read('>Q'); i += 1
        elif tag == 15: read('>BH')
        else: raise ValueError('Unsupported constant-pool tag: ' + str(tag))
        i += 1
    access, this, super_class, count = read('>HHHH')
    interfaces = [cp[cp[read('>H')[0]]] for _ in range(count)]
    members = {}
    for kind in ('field', 'method'):
        count, = read('>H')
        for _ in range(count):
            flags, name, descriptor, attrs = read('>HHHH')
            synthetic = bool(flags & 0x1000)
            for _ in range(attrs):
                attr, size = read('>HI')
                synthetic |= cp[attr] == 'Synthetic'
                pos += size
            if not synthetic and not cp[name].startswith('access$'):
                members[kind + ' ' + cp[name] + cp[descriptor]] = flags & 0x0dff
    references = {cp[cp[index]] for index in class_indexes}
    for value in cp:
        if isinstance(value, str): references.update(re.findall(r'L([^;]+);', value))
    return {'major': major, 'access': access,
            'super': cp[cp[super_class]] if super_class else None,
            'interfaces': interfaces, 'members': members, 'references': sorted(references)}


def inspect(path):
    """Read class APIs from path. Returns dictionary keyed by archive path."""
    with zipfile.ZipFile(path) as archive:
        return {name: class_api(archive.read(name)) for name in archive.namelist() if name.endswith('.class')}


def main():
    """Compare CLI JAR paths and emit JSON. Returns nothing; differences are explicit."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('reference', type=Path)
    parser.add_argument('rebuilt', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--allow-major-class', action='append', default=[],
                        help='Allow an exact archive class path to retain its OEM major version.')
    args = parser.parse_args()
    old, new = inspect(args.reference), inspect(args.rebuilt)
    differences = []
    for name in sorted(old.keys() & new.keys()):
        a, b = old[name], new[name]
        for field in ('super', 'interfaces'):
            if a[field] != b[field]: differences.append({'class': name, field: [a[field], b[field]]})
        for member in sorted(a['members'].keys() | b['members'].keys()):
            before, after = a['members'].get(member), b['members'].get(member)
            if before != after:
                differences.append({'class': name, 'member': member, 'before': before, 'after': after})
    allowed = set(args.allow_major_class)
    assert all(value['major'] == 46 or name in allowed for name, value in new.items()), 'Non Java-1.2 class found'
    missing = old.keys()-new.keys()
    missing_names = {name[:-6] for name in missing}
    dangling = [{'class': name, 'reference': ref} for name, api in new.items()
                for ref in api['references'] if ref in missing_names]
    public_missing = [diff for diff in differences if old[diff['class']]['access'] & 1
                      and ('member' not in diff or
                           ((diff.get('before') or 0) & 5 and
                            diff.get('before') != diff.get('after')))]
    assert not dangling, 'Rebuilt JAR references omitted classes: '+str(dangling)
    assert not public_missing, 'Public/protected API changed: '+str(public_missing)
    report = {'reference_sha256': hashlib.sha256(args.reference.read_bytes()).hexdigest(),
              'rebuilt_sha256': hashlib.sha256(args.rebuilt.read_bytes()).hexdigest(),
              'reference_classes': len(old), 'rebuilt_classes': len(new),
              'missing_classes': sorted(old.keys()-new.keys()), 'extra_classes': sorted(new.keys()-old.keys()),
              'descriptor_differences': differences,
              'class_versions': 'MAJOR_46_EXCEPT_ALLOWED_OEM',
              'allowed_major_classes': sorted(allowed)}
    report['omitted_class_references'] = dangling
    report['public_protected_api_missing'] = public_missing
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2, ensure_ascii=False)+'\n', encoding='utf-8')
    print('HMI_API_COMPARISON', json.dumps({k: len(v) if k == 'descriptor_differences' else v for k,v in report.items()}))


if __name__ == '__main__': main()
