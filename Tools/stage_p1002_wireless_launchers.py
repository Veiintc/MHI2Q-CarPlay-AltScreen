#!/usr/bin/env python3
"""Stage the P1002 Smartphone Integrator owner routing and exact archive rollback."""

import argparse
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import re
import shlex
import tempfile


ARCHIVE_SHA256 = '4e591bc5925c54794a161b18067b7e6f0c4835f97e4f89536ab140647802f341'
RUNTIME = '/mnt/app/root/p1002-wireless'
STOCK_DIO = '/mnt/app/eso/bin/apps/dio_manager'
SI_CONFIG = '/etc/eso/production/smartphone_integrator.json'
LEXICAL = re.compile(r'"(?:\\.|[^"\\])*"|/\*.*?\*/|//[^\r\n]*|#[^\r\n]*|[{}]', re.S)
TRAILING = re.compile(r'"(?:\\.|[^"\\])*"|,(?=\s*[}\]])', re.S)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def parse_config(text):
    clean = LEXICAL.sub(lambda token: '' if token[0].startswith(('/', '#')) else token[0], text)
    clean = TRAILING.sub(lambda token: '' if token[0] == ',' else token[0], clean)
    return json.loads(clean)


def carplay_object(text):
    headings = list(re.finditer(r'(?m)^\s*"carplay"\s*:\s*\{', text))
    require(len(headings) == 1, 'Expected one archived carplay launcher object')
    start = headings[0].end() - 1
    depth = 0
    for token in LEXICAL.finditer(text, start):
        if token[0] == '{':
            depth += 1
        elif token[0] == '}':
            depth -= 1
            if not depth:
                return start, token.end()
    raise ValueError('Archived carplay launcher is incomplete')


def reroute(archive, runtime=RUNTIME):
    require(hashlib.sha256(archive).hexdigest() == ARCHIVE_SHA256,
            'Smartphone Integrator config differs from the verified P1002 archive')
    text = archive.decode('utf-8')
    original = parse_config(text)
    entry = original['children']['carplay']
    require(entry['path'] + '/' + entry['exec'] == STOCK_DIO, 'Unexpected original DIO executable')
    require(entry['params'] in ('', []), 'Wireless supervisor requires explicit handling of original DIO arguments')
    preloads = [value for value in entry['envs'] if value.startswith('LD_PRELOAD=')]
    require(len(preloads) == 1 and preloads[0] != 'LD_PRELOAD=', 'Expected exactly one original preload chain')

    start, end = carplay_object(text)
    block = text[start:end]
    for field, replacement in (('exec', 'p1002_wired_launcher.sh'), ('path', runtime)):
        pattern = rf'("{field}"\s*:\s*){re.escape(json.dumps(entry[field]))}'
        block, count = re.subn(pattern, lambda item: item[1] + json.dumps(replacement), block)
        require(count == 1, f'Archived DIO {field} did not match its original token')
    block, count = re.subn(r',\s*' + re.escape(json.dumps(preloads[0])), '', block)
    require(count == 1, 'Could not remove the preload from the owner helper environment')
    updated = text[:start] + block + text[end:]
    expected = deepcopy(original)
    expected_entry = expected['children']['carplay']
    expected_entry.update(exec='p1002_wired_launcher.sh', path=runtime)
    expected_entry['envs'].remove(preloads[0])
    require(parse_config(updated) == expected, 'The launcher edit changed another factory setting')
    return updated.encode('utf-8'), preloads[0].partition('=')[2], entry


def launchers(stock_preload, runtime=RUNTIME, dio=STOCK_DIO, *, with_si_transport=False):
    runtime = shlex.quote(runtime)
    dio = shlex.quote(dio)
    preload = shlex.quote(stock_preload)
    child_mode = 'child_mode=${MHI2Q_DIO_OWNER_MODE:-}\n' if with_si_transport else ''
    wired_entry = f'''#!/bin/sh
set -eu
H={runtime}
export H
{child_mode}unset LD_PRELOAD MHI2Q_DIO_OWNER_CLAIMED MHI2Q_DIO_OWNER_MODE MHI2Q_DIO_GENERATION_PUBLISHED || :
export OWNER_FILE=/mnt/persist/.mhi2q_dio_generation
export MHI2Q_DIO_OWNER_LOCK=/mnt/persist/.mhi2q_dio_owner.lock
export MHI2Q_DIO_WIRED_PRIORITY_LOCK=/mnt/persist/.mhi2q_dio_wired_priority.lock
export MHI2Q_DIO_PUBLISH_OWNER=1 MHI2Q_REQUIRE_BRIDGE_QUIESCE=1
'''
    if with_si_transport:
        wired_entry += """case "$child_mode" in
    wireless)
        [ -n "${MHI2Q_CP_SI_EPOCH:-}" ] && [ -n "${MHI2Q_CP_SI_SESSION:-}" ] &&
            [ -n "${MHI2Q_CP_SI_LINK:-}" ] && [ -n "${MHI2Q_CP_SI_PARENT_PID:-}" ] || exit 78
        case "${MHI2Q_CP_SI_STATE_SOCKET:-}" in /*) ;; *) exit 78 ;; esac
        [ -r "$H/wireless_carplay.env" ] || exit 78
        . "$H/wireless_carplay.env" || exit 78
        export MHI2Q_CP_MDNS_MANAGED=1
        exec "$H/dio_owner_exec" wireless "$H/carplay_startup.sh" "$@"
        ;;
    wired|'')
        unset MHI2Q_CP_SI_EPOCH MHI2Q_CP_SI_SESSION MHI2Q_CP_SI_LINK || :
        unset MHI2Q_CP_SI_PARENT_PID MHI2Q_CP_SI_STATE_SOCKET || :
        exec "$H/dio_owner_exec" wired "$H/carplay_startup.sh" "$@"
        ;;
    *) exit 78 ;;
esac
"""
    else:
        wired_entry += '''if [ "$#" -gt 0 ]; then
    exec "$H/dio_owner_exec" wired "$H/carplay_startup.sh" "$@"
fi
exec "$H/dio_owner_exec" wired "$H/carplay_startup.sh"
'''
    start_dio = f'''#!/bin/sh
set -eu
H={runtime}
export H
if [ "${{MHI2Q_DIO_OWNER_CLAIMED:-}}" != 1 ]; then
    echo '[p1002-dio] owner lock was not claimed' >&2
    exit 78
fi
case "${{MHI2Q_DIO_OWNER_MODE:-}}" in
    wired)
        LD_PRELOAD={preload}
        ;;
    wireless)
        [ "${{MHI2Q_DIO_GENERATION_PUBLISHED:-}}" = 1 ] || exit 78
        [ "${{MHI2Q_CP_RECEIVER:-}}" = stock210 ] || exit 78
        [ -r "$H/libcarplay_wireless_stock210.so" ] &&
            [ -r "$H/libdio_receiver_bridge.so" ] &&
            [ -r "$H/libcarplay_wireless_apac.so" ] || exit 78
        export AUDIO_SPATIAL_CODEC_LIB="$H/libcarplay_wireless_apac.so"
        export LD_LIBRARY_PATH=/mnt/app/eso/lib${{LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}}
        LD_PRELOAD="$H/libcarplay_wireless_stock210.so:$H/libdio_receiver_bridge.so"
        ;;
    *) exit 78 ;;
esac
export LD_PRELOAD
if [ "$#" -gt 0 ]; then exec {dio} "$@"; fi
exec {dio}
'''
    wireless_entry = f'''#!/bin/sh
set -eu
H={runtime}
export H
unset LD_PRELOAD MHI2Q_DIO_OWNER_CLAIMED MHI2Q_DIO_OWNER_MODE || :
unset MHI2Q_DIO_GENERATION_PUBLISHED MHI2Q_CP_SI_CONTROL MHI2Q_CP_SI_EPOCH || :
export OWNER_FILE=/mnt/persist/.mhi2q_dio_generation
export MHI2Q_DIO_OWNER_LOCK=/mnt/persist/.mhi2q_dio_owner.lock
export MHI2Q_DIO_WIRED_PRIORITY_LOCK=/mnt/persist/.mhi2q_dio_wired_priority.lock
export MHI2Q_REQUIRE_BRIDGE_QUIESCE=1
export MHI2Q_CP_CONFIG="$H/wireless_carplay.env"
[ -r "$MHI2Q_CP_CONFIG" ] || exit 78
exec /bin/sh "$H/wireless_dio_supervisor.sh"
'''
    return {'p1002_wired_launcher.sh': wired_entry, 'carplay_startup.sh': start_dio,
            'start_p1002_wireless.sh': wireless_entry}


def stage(archived, payload, output, *, with_si_transport=False):
    report = json.loads((payload / 'payload-manifest.json').read_text(encoding='utf-8'))
    require(report['target'] == 'MHI2Q_CN_AUG22_P1002' and not report['installable'],
            'Expected the offline P1002 wireless payload')
    expected = {'hooks/dio_owner_exec', 'hooks/libcarplay_wireless_stock210.so',
                'hooks/libdio_receiver_bridge.so', 'hooks/libcarplay_wireless_apac.so',
                'integration/wireless_dio_supervisor.sh'}
    for file in expected:
        require(hashlib.sha256((payload / file).read_bytes()).hexdigest() == report['files'][file],
                f'Wireless payload differs: {file}')

    original = archived.read_bytes()
    updated, preload, entry = reroute(original)
    scripts = launchers(preload, with_si_transport=with_si_transport)
    output.parent.mkdir(parents=True, exist_ok=True)
    if output.exists():
        raise FileExistsError(f'Launcher stage already exists: {output}')
    with tempfile.TemporaryDirectory(prefix='p1002-launch-', dir=output.parent) as working:
        ready = Path(working) / 'ready'
        for section in ('config', 'rollback', 'launchers'):
            (ready / section).mkdir(parents=True)
        (ready / 'config/smartphone_integrator.json').write_bytes(updated)
        (ready / 'rollback/smartphone_integrator.json').write_bytes(original)
        for name, script in scripts.items():
            (ready / 'launchers' / name).write_text(script, encoding='ascii', newline='\n')
        manifest = {
            'target': 'MHI2Q_CN_AUG22_P1002', 'runtime_directory': RUNTIME,
            'config_path': SI_CONFIG, 'archive_config_sha256': ARCHIVE_SHA256,
            'wired_executable': STOCK_DIO, 'wired_preload': preload.split(':'),
            'wired_startup_timeout_ms': entry['startupTimeout'],
            'wireless_payload_sha256': hashlib.sha256((payload / 'payload-manifest.json').read_bytes()).hexdigest(),
            'files': {file.relative_to(ready).as_posix(): hashlib.sha256(file.read_bytes()).hexdigest()
                      for file in sorted(ready.glob('*/*'))},
            'pending': ['compare the active launcher config with the rollback bytes',
                        'validate vehicle wireless configuration and owner handoff in QNX'],
            'installable': False, 'runtime_verified': False,
        }
        if with_si_transport:
            manifest['si_child_name'] = 'p1002_wired_launcher.sh'
            manifest['pending'].append('wireless child requires the P1002 SI ABI 2 adapter')
        (ready / 'launcher-manifest.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf-8')
        ready.rename(output)
    print(f'Staged {len(manifest["files"])} P1002 launcher and rollback files')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('archived', 'payload', 'output'):
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--with-si-transport', action='store_true')
    args = parser.parse_args()
    try:
        stage(args.archived, args.payload, args.output, with_si_transport=args.with_si_transport)
    except (OSError, ValueError) as error:
        raise SystemExit(str(error)) from error
