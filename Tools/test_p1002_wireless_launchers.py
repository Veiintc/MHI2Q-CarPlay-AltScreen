#!/usr/bin/env python3
"""Run the P1002 launcher shell code against disposable owner and DIO doubles."""

import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile

from stage_p1002_wireless_launchers import launchers, reroute


def executable(file, content):
    file.write_text(content, encoding='ascii', newline='\n')
    file.chmod(0o755)


def test_routes(bash, archive):
    planned, original_preload, _ = reroute(archive)
    assert planned != archive
    try:
        reroute(archive + b' ')
    except ValueError:
        pass
    else:
        raise AssertionError('modified launcher archive was accepted')

    with tempfile.TemporaryDirectory(prefix='p1002 launch test ') as temporary:
        root = Path(temporary)
        log = root / 'calls.log'
        dio = root / 'stock-dio'
        for name, script in launchers(original_preload, root.as_posix(), dio.as_posix()).items():
            executable(root / name, script)
        executable(root / 'dio_owner_exec', '''#!/bin/sh
printf 'owner:%s:%s:%s\n' "$1" "${LD_PRELOAD:-}" "${MHI2Q_DIO_OWNER_CLAIMED:-}" >> "$CALL_LOG"
[ "${DENY_OWNER:-0}" = 0 ] || exit 75
export MHI2Q_DIO_OWNER_CLAIMED=1 MHI2Q_DIO_GENERATION_PUBLISHED=1
export MHI2Q_DIO_OWNER_MODE="$1"
shift
exec "$@"
''')
        interpreter = Path(sys.executable).as_posix()
        if os.name == 'nt':
            interpreter = '/' + interpreter[0].lower() + interpreter[2:]
        executable(dio, f'#!{interpreter}\n' + '''import os, sys
e = os.environ
library_path = e['LD_LIBRARY_PATH']
if os.name == 'nt':
    msys_prefix = e['P1002_TEST_MSYS_ROOT'].replace(chr(92), '/') + '/mnt/app/eso/lib;'
    converted = library_path.replace(chr(92), '/')
    if converted.startswith(msys_prefix):
        library_path = '/mnt/app/eso/lib:' + converted[len(msys_prefix):]
with open(e['CALL_LOG'], 'a') as log:
    print('dio:' + e['MHI2Q_DIO_OWNER_MODE'] + ':' + e['LD_PRELOAD'], file=log)
    print('factory:' + library_path + ':' + e['IPL_CONFIG_DIR_DIO_MANAGER'], file=log)
    if e.get('AUDIO_SPATIAL_CODEC_LIB'):
        print('apac:' + e['AUDIO_SPATIAL_CODEC_LIB'], file=log)
    if e.get('MHI2Q_CP_MDNS_MANAGED') == '1':
        print('si:' + ':'.join(e['MHI2Q_CP_SI_' + name] for name in ('EPOCH', 'SESSION', 'LINK', 'PARENT_PID')), file=log)
    for arg in sys.argv[1:]:
        print('arg:' + arg, file=log)
''')
        executable(root / 'wireless_dio_supervisor.sh', '''#!/bin/sh
[ "$MHI2Q_CP_CONFIG" = "$H/wireless_carplay.env" ] || exit 92
[ "$MHI2Q_DIO_OWNER_LOCK" = /mnt/persist/.mhi2q_dio_owner.lock ] || exit 93
export MHI2Q_CP_RECEIVER=stock210
exec "$H/dio_owner_exec" wireless "$H/carplay_startup.sh"
''')
        env = dict(os.environ, CALL_LOG=log.as_posix(), LD_LIBRARY_PATH='factory-libdir',
                   P1002_TEST_MSYS_ROOT=Path(bash).resolve().parent.parent.as_posix(),
                   IPL_CONFIG_DIR_DIO_MANAGER='/etc/eso/production',
                   MHI2Q_DIO_OWNER_CLAIMED='stale-claim', MHI2Q_CP_SI_EPOCH='stale-epoch')
        env.pop('LD_PRELOAD', None)
        if os.name == 'nt':
            env['MSYS2_ENV_CONV_EXCL'] = 'LD_PRELOAD;LD_LIBRARY_PATH;IPL_CONFIG_DIR_DIO_MANAGER;AUDIO_SPATIAL_CODEC_LIB'

        def run(name, args=(), extra=None):
            log.write_text('')
            # Introduce the stale value after the host shell is running. The
            # vehicle's patched SI entry starts its shell without LD_PRELOAD.
            result = subprocess.run([str(bash), '--noprofile', '--norc', '-c',
                                     'unset() { command unset "$@"; return 1; }; export LD_PRELOAD=stale-preload; . "$0" "$@"',
                                     (root / name).as_posix(), *args], cwd=root,
                                    capture_output=True, text=True, env={**env, **(extra or {})}, timeout=15)
            if result.returncode not in (0, 75, 78):
                raise RuntimeError(f'{name} exited with {result.returncode}: {result.stderr.strip()}')
            return result.returncode, log.read_text().splitlines()

        code, seen = run('p1002_wired_launcher.sh', ('with space', '--factory-argument'))
        assert code == 0 and seen == ['owner:wired::', f'dio:wired:{original_preload}',
                                      'factory:factory-libdir:/etc/eso/production',
                                      'arg:with space', 'arg:--factory-argument'], (code, seen)
        code, seen = run('p1002_wired_launcher.sh')
        assert code == 0 and seen == ['owner:wired::', f'dio:wired:{original_preload}',
                                      'factory:factory-libdir:/etc/eso/production'], (code, seen)
        code, seen = run('p1002_wired_launcher.sh', extra={'DENY_OWNER': '1'})
        assert code == 75 and seen == ['owner:wired::'], (code, seen)
        code, seen = run('carplay_startup.sh', extra={'MHI2Q_DIO_OWNER_MODE': 'wireless'})
        assert code == 78 and not seen, (code, seen)
        assert run('start_p1002_wireless.sh') == (78, [])

        (root / 'wireless_carplay.env').touch()
        code, seen = run('start_p1002_wireless.sh')
        assert code == 78 and seen == ['owner:wireless::'], (code, seen)
        hook, bridge, apac = (root / name for name in ('libcarplay_wireless_stock210.so',
                               'libdio_receiver_bridge.so', 'libcarplay_wireless_apac.so'))
        for file in (hook, bridge, apac):
            file.touch()
        code, seen = run('start_p1002_wireless.sh')
        assert code == 0 and seen[:4] == [
            'owner:wireless::', f'dio:wireless:{hook.as_posix()}:{bridge.as_posix()}',
            'factory:/mnt/app/eso/lib:factory-libdir:/etc/eso/production', f'apac:{apac.as_posix()}',
        ], (code, seen)

        name = 'p1002_wired_launcher.sh'
        script = launchers(original_preload, root.as_posix(), dio.as_posix(), with_si_transport=True)[name]
        executable(root / name, script)
        si = {'MHI2Q_DIO_OWNER_MODE': 'wireless', 'MHI2Q_CP_SI_EPOCH': '1a', 'MHI2Q_CP_SI_SESSION': '2',
              'MHI2Q_CP_SI_LINK': '3', 'MHI2Q_CP_SI_PARENT_PID': '4', 'MHI2Q_CP_SI_STATE_SOCKET': '/tmp/si.sock'}
        config = root / 'wireless_carplay.env'
        config.write_text('export MHI2Q_CP_RECEIVER=stock210\n', encoding='ascii')
        assert run(name, extra={**si, 'MHI2Q_CP_SI_LINK': ''}) == (78, [])
        assert run(name, extra={**si, 'MHI2Q_CP_SI_STATE_SOCKET': 'relative.sock'}) == (78, [])
        assert run(name, extra={**si, 'DENY_OWNER': '1'}) == (75, ['owner:wireless::'])
        code, seen = run(name, ('wireless argument',), si)
        assert code == 0 and seen == [
            'owner:wireless::', f'dio:wireless:{hook.as_posix()}:{bridge.as_posix()}',
            'factory:/mnt/app/eso/lib:factory-libdir:/etc/eso/production', f'apac:{apac.as_posix()}',
            'si:1a:2:3:4', 'arg:wireless argument',
        ], (code, seen)
        code, seen = run(name, extra={**si, 'MHI2Q_DIO_OWNER_MODE': 'wired'})
        assert code == 0 and seen == ['owner:wired::', f'dio:wired:{original_preload}',
                                      'factory:factory-libdir:/etc/eso/production'], (code, seen)


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--bash', type=Path, required=True)
    cli.add_argument('--archive', type=Path, required=True)
    args = cli.parse_args()
    test_routes(args.bash, args.archive.read_bytes())
    print('PASS: exact archive; wired env/args; denied takeover; wireless startup, missing payload and SI-owned child routing.')
