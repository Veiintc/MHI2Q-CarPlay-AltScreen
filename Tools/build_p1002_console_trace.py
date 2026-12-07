#!/usr/bin/env python3
"""Build a P1002 console-key diagnostic JAR on top of the captured installed JAR."""

import argparse
from copy import copy
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

from verify_hmi import class_api


STOCK_SHA256 = 'a89b22aa495b410c46e5c2941c6f18cfa8933c00616ea0135bca047b01f95bd1'
INSTALLED_SHA256 = 'cde6169896acd35fee906483bfdcd2f61fb2cd17ecd976d7d5d140832fc86a84'
OEM_ENTRIES = ('de/audi/kbd/dsi/KbdListener.class', 'de/audi/kbd/hmi/VirtualButtonHandler.class')
TRACE_ENTRY = 'com/veintc/carplay/diagnostics/P1002ConsoleKeyTrace.class'


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run(log, *command):
    command = [str(arg) for arg in command]
    log.write('COMMAND ' + json.dumps(command) + '\n')
    log.flush()
    subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=60)


def build(stock, installed, output, jdk):
    if sha256(stock) != STOCK_SHA256 or sha256(installed) != INSTALLED_SHA256:
        raise ValueError('Expected the verified P1002 firmware conversion and captured installed HMI JAR')
    tools = Path(__file__).resolve().parent
    suffix = '.exe' if os.name == 'nt' else ''
    java, javac = (jdk / 'bin' / (tool + suffix) for tool in ('java', 'javac'))
    output.mkdir(parents=True)
    with tempfile.TemporaryDirectory(prefix='p1002-console-build-') as temp, (output / 'build.log').open('w') as log:
        work = Path(temp)
        host, source, overlay, replay = (work / name for name in ('host', 'stock', 'overlay', 'replay'))
        for folder in (host, source, overlay, replay):
            folder.mkdir()
        with zipfile.ZipFile(stock) as archive:
            for entry in OEM_ENTRIES:
                archive.extract(entry, source)
        run(log, javac, '-Xlint:-options', '-source', '1.3', '-target', '1.2', '-encoding', 'UTF-8',
            '-d', overlay, tools / 'P1002ConsoleKeyTrace.java')
        run(log, javac, '-XDignore.symbol.file', '-d', host, tools / 'P1002ConsoleTracePatch.java')
        run(log, java, '-cp', host, 'P1002ConsoleTracePatch', source, overlay)
        entries = {file.relative_to(overlay).as_posix(): file.read_bytes() for file in overlay.rglob('*.class')}
        if set(entries) != {*OEM_ENTRIES, TRACE_ENTRY} or class_api(entries[TRACE_ENTRY])['major'] != 46:
            raise ValueError('Unexpected diagnostic classes or Java version')
        for entry in OEM_ENTRIES:
            original = class_api((source / entry).read_bytes())
            patched = class_api(entries[entry])
            for field in ('major', 'access', 'super', 'interfaces', 'members'):
                if original[field] != patched[field]:
                    raise ValueError(f'{entry}: changed OEM {field}')

        classpath = os.pathsep.join(str(path) for path in (overlay, stock, installed))
        run(log, javac, '-XDignore.symbol.file', '-cp', classpath, '-d', host,
            tools / 'tests/P1002KeyboardReplayTest.java', tools / 'tests/P1002ConsoleTraceTest.java')

        candidate = work / 'trace.jar'
        with zipfile.ZipFile(installed) as base:
            base_names = base.namelist()
            if len(base_names) != len(set(base_names)) or set(base_names) & entries.keys():
                raise ValueError('Installed JAR overlaps the diagnostic overlay')
            with zipfile.ZipFile(candidate, 'w') as jar:
                for info in base.infolist():
                    jar.writestr(copy(info), base.read(info.filename))
                for name, data in sorted(entries.items()):
                    info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0))
                    jar.writestr(info, data, compress_type=zipfile.ZIP_DEFLATED)
            with zipfile.ZipFile(candidate) as jar:
                if jar.testzip() is not None or set(jar.namelist()) != set(base_names) | entries.keys():
                    raise ValueError('Diagnostic JAR content check failed')
                if any(base.read(name) != jar.read(name) for name in base_names):
                    raise ValueError('An installed HMI entry changed')
        host_classpath = os.pathsep.join(str(path) for path in (host, candidate, stock))
        run(log, java, '-Xverify:all', '-cp', host_classpath, 'P1002ConsoleTraceTest', replay)
        run(log, java, '-Xverify:all', '-cp', host_classpath, 'P1002KeyboardReplayTest')
        jar_path = output / 'carplay_hook-console-trace.jar'
        jar_path.write_bytes(candidate.read_bytes())

    report = {
        'vehicle_validation': 'pending',
        'installed_jar_sha256': INSTALLED_SHA256,
        'stock_jar_sha256': STOCK_SHA256,
        'diagnostic_jar_sha256': sha256(jar_path),
        'preserved_installed_entries': len(base_names),
        'added_entries': {name: class_api(data)['major'] for name, data in sorted(entries.items())},
        'host_replay': 'passed',
        'enable_marker': '/tmp/p1002-console-keys.enabled',
        'trace_log': '/tmp/p1002-console-keys.log',
    }
    (output / 'build-report.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
    print(json.dumps(report, indent=2))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ('stock', 'installed', 'output', 'jdk8'):
        parser.add_argument('--' + option, type=Path, required=True)
    args = parser.parse_args()
    build(args.stock.resolve(), args.installed.resolve(), args.output.resolve(), args.jdk8.resolve())
