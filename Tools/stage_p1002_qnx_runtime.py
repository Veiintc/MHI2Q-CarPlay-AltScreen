#!/usr/bin/env python3
"""Prepare the pinned P1002 wireless runtime sources for a QNX build host."""

import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile

from build_p1002_dio_patch import render_patch
from build_p1002_dio_profile import DIO_SHA256
from build_p1002_receiver_profile import REFERENCE_COMMIT
from link_p1002_qnx_runtime import JOBS, digest


BLOBS = {
    'LICENSE': 'f288702d2fa16d3cdf0035b15a9fcbc552cd88e7',
    'NOTICE.md': '671d6203ac34f4b05cc51e9c5f98f645c5d6ead1',
    'wireless/integration/bridge_quiesce.h': 'eb34f7a3919d013d6ac85345f3d7896274a2ae68',
    'wireless/integration/dio_owner_exec.c': '4e02ccee533e718b289bbb0c45bbeb6da051e2a8',
    'wireless/integration/mdns_probe.c': '690afc902fe958f9875ac2e23242deabe1f3521a',
    'wireless/integration/wireless_dio_supervisor.c': '337c3a062f140de9cc3740edb78a86eba687576b',
    'wireless/integration/wireless_runtime.c': '6affc138a88a207c87d785e5ee1ca2ffb42c77f1',
    'wireless/receiver_bridge/bridge.c': '4253c33c1b9c5a4664ecdeb9013e1da09c583651',
    'wireless/receiver_bridge/capture_probe.c': '2b10d62b861760b9824ae8f8ce8b0efd814265dc',
    'wireless/receiver_bridge/listener_policy.h': '170f8a5e5e82cec8cfb95e4cc4a6c20115da5c0b',
    'wireless/receiver_bridge/now_playing.c': 'd20b8ceabe0f1ac8063f82afda69eb26aea44c57',
    'wireless/receiver_bridge/now_playing.h': '54768194394e885f77354067153a190035a3fddb',
    'wireless/receiver_bridge/property_handoff.c': 'fe9bdf737464751dc17850955b35701392e1d55a',
    'wireless/receiver_bridge/protocol.h': 'ea2d767f90eff8762f4b612080267f5d4ecefcf9',
    'wireless/receiver_bridge/semantic_delivery.h': '4f369540514cb61c49dc45d1de3ac4b6da5ed9fc',
    'wireless/receiver_bridge/si_guard.h': 'f442802c1e4b19918422225a73f6ad7983d9c8db',
    'wireless/receiver_bridge/si_location.c': '6720eb65f5bbb6117ba868756fdd133a0394a0f2',
    'wireless/receiver_bridge/si_state.c': '901ffb1b61b1451242eb303203d71956d9d998fc',
    'wireless/receiver_bridge/si_transport.c': '7c09fec2a1f2b4c2cf9674f73ac2b32941ff3d8a',
    'wireless/si/si_child_state.h': 'b7bc0f4c91797631328ec14d5adba5774914e23e',
    'wireless/si/si_control_client.c': 'b544f7e73875ea4f4b222516818efafb04faebad',
    'wireless/si/si_wire.c': '4fb94c7ddcdd00d7fe0fcfe00ae9515df6667f0c',
    'wireless/si/si_wire.h': '24b32643a3ab3ba626d01c9ff88e296f898ae910',
}


def stage_sources(upstream, dio_manager, output, *, with_si_transport=False):
    patch = render_patch(dio_manager, upstream, with_si_transport=with_si_transport).encode('utf-8')
    output.parent.mkdir(parents=True, exist_ok=True)
    if output.exists():
        raise FileExistsError(f'Source stage already exists: {output}')
    with tempfile.TemporaryDirectory(prefix='p1002-qnx-source-', dir=output.parent) as working:
        stage = Path(working).resolve() / 'ready'
        stage.mkdir()
        for relative, expected in BLOBS.items():
            data = (upstream / relative).read_bytes()
            actual = hashlib.sha1(f'blob {len(data)}\0'.encode() + data).hexdigest()
            if actual != expected:
                raise ValueError(f'{relative} differs from the pinned upstream Git blob')
            path = stage / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        delta = stage / 'p1002-stock210-dio.patch'
        delta.write_bytes(patch)
        apply = ['git', 'apply', '--no-index']
        subprocess.run([*apply, '--check', delta.name], cwd=stage, check=True, timeout=15)
        subprocess.run([*apply, delta.name], cwd=stage, check=True, timeout=15)
        tools = Path(__file__).resolve().parent
        helpers = ('link_p1002_qnx_runtime.py', 'build_p1002_receiver_profile.py')
        if with_si_transport:
            helpers += ('p1002_dlsym_compat.h', 'p1002_dlsym_compat.c')
        for name in helpers:
            (stage / name).write_bytes((tools / name).read_bytes())
        report = {'target': 'MHI2Q_CN_AUG22_P1002', 'upstream_commit': REFERENCE_COMMIT,
                  'dio_manager_sha256': DIO_SHA256, 'jobs': list(JOBS), 'runtime_verified': False,
                  'files': {name: digest(stage / name) for name in (*BLOBS, *helpers, delta.name)}}
        if with_si_transport:
            report['si_transport_profile'] = True
            report['qnx_symbol_compat'] = {'header': 'p1002_dlsym_compat.h', 'source': 'p1002_dlsym_compat.c'}
        (stage / 'build-inputs.json').write_text(json.dumps(report, indent=2) + '\n', encoding='utf-8')
        stage.rename(output)
    print(f'Staged {len(report["files"])} verified inputs for {len(JOBS)} native runtime targets')


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ('upstream', 'dio-manager', 'output'):
        cli.add_argument('--' + name, required=True, type=Path)
    cli.add_argument('--with-si-transport', action='store_true')
    args = cli.parse_args()
    try:
        stage_sources(args.upstream, args.dio_manager, args.output, with_si_transport=args.with_si_transport)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        raise SystemExit(str(error)) from error
