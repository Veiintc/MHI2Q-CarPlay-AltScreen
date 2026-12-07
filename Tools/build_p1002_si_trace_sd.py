"""Package the SI diagnostics as one reversible adapter replacement over r2."""
import argparse
import json
from pathlib import Path
import re

from build_p1002_receiver_profile import pinned_bytes
from build_p1002_si_sd import ROOT, native_binary, publish_bundle, sha

SD = 'P1002-Wireless-SI-Trace-r3'
APP = '/mnt/app'
RUNTIME = APP + '/root/p1002-wireless'
ADAPTER = RUNTIME + '/si/libsi_adapter.so'
R2 = ROOT / 'outputs/p1002-wireless-si-sd-20261207-r2/P1002-Wireless-SI-Trial-r2'
STAGE = ROOT / 'outputs/p1002-wireless-si-stage2-r3-trace'
R2_ADAPTER = 'e21d34ad720cbede0b91c84a7530960d53407a895f03c9591cc42d69448428e3'


def overlay_installer(original):
    text = original.decode('ascii')
    text, owned = re.subn(r'^owned\(\) \{\n.*?^\}', 'owned() { :; }', text, flags=re.S | re.M)
    mapping = f'payload/libsi_adapter.so {ADAPTER} reference/libsi_adapter.so 755'
    text, replaced = re.subn(r"(?<=done <<'MAP'\n).*?(?=\nMAP)", mapping, text, count=1, flags=re.S)
    if owned != 1 or replaced != 1:
        raise ValueError('r2 installer layout changed')
    text = text.replace('P1002 SI trial:', 'P1002 SI trace:')
    return text.replace('reboot MMI, then run START.sh', 'reboot MMI, then run START.sh and COLLECT-SI.sh').encode('ascii')


def build(zig, sdk, output, stage=STAGE, r2=R2):
    r2_manifest = json.loads((r2 / 'manifest.json').read_text(encoding='ascii'))['files']
    built = json.loads((stage / 'adapter-build.json').read_text(encoding='ascii'))
    replay = json.loads((stage / 'adapter-guard-arm-replay.json').read_text(encoding='ascii'))
    if built['adapter_abi'] != 2 or built['trace_capacity'] != 64 or replay.get('ready') != 1:
        raise ValueError('Expected a replayed ABI 2 trace adapter')
    if built['candidate_sha256'] != r2_manifest['payload/smartphone_integrator']:
        raise ValueError('Expected the existing r2 SI image')

    def r2_file(name):
        return pinned_bytes(r2 / name, r2_manifest[name])

    def build_files(work):
        guard_paths = {
            f'{APP}/eso/bin/apps/smartphone_integrator': 'payload/si_startup',
            f'{RUNTIME}/si/smartphone_integrator': 'payload/smartphone_integrator',
            f'{RUNTIME}/libdio_receiver_bridge.so': 'payload/libdio_receiver_bridge.so',
            f'{RUNTIME}/p1002_wired_launcher.sh': 'payload/p1002_wired_launcher.sh',
        }
        guards = ''.join(f'{r2_manifest[source]} {target}\n' for target, source in guard_paths.items())
        files = {name: r2_file(name) for name in (
            'PREFLIGHT.sh', 'INSTALL.sh', 'RESTORE.sh', 'START.sh', 'LICENSE', 'NOTICE.md', 'payload/si_startup',
        )}
        files.update({
            'baseline-status.txt': b'verified\n',
            'untouched.txt': r2_file('untouched.txt') + guards.encode('ascii'),
            'reference/libsi_adapter.so': pinned_bytes(r2 / 'payload/libsi_adapter.so', R2_ADAPTER),
            'payload/libsi_adapter.so': pinned_bytes(stage / 'libsi_adapter.stage2.so', built['adapter_sha256']),
            'payload/si_trace_reader': native_binary(zig, sdk, work, 'p1002_si_trace_reader', ('-l:libsocket.so.3',)),
            'integration/install_si_trial.sh': overlay_installer(r2_file('integration/install_si_trial.sh')),
            'COLLECT-SI.sh': b'''#!/bin/sh
set -eu
case "$0" in */*) HERE=${0%/*} ;; *) HERE=. ;; esac
LD_LIBRARY_PATH="/mnt/app/armle/lib:/mnt/app/armle/usr/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
export LD_LIBRARY_PATH
exec "$HERE/payload/si_trace_reader"
''',
            'README.txt': '''P1002 / MU1002 无线 SI 诊断补丁 r3

适用于车上已经安装 SI ABI 2 r2 的情况。从 SD 执行 PREFLIGHT.sh、INSTALL.sh，然后停车重启 MMI。
保持手机 USB 拔出，执行 START.sh 观察一次无线连接。异常出现后立即执行 COLLECT-SI.sh。
RESTORE.sh 恢复 r2 的适配器。若需回到 v7，先执行本包 RESTORE.sh，再执行 r2 RESTORE.sh，最后重启 MMI。

记录仅保留最新 64 条，使用车机单调时间（毫秒）。每行依次为时间、事件、三个数值。
state: 原厂 app、原厂 state、标志位（1 有原厂设备，2 匹配当前设备，4 有子进程，8 有待处理有线会话）。
activate: SI 返回码、原厂 app、原厂 state。connect: 请求的 app、是否被阻止、保留。
connector: 是否准入、保留、保留。prepare: 是否重试、接收器锁是否可用、是否通过准入。
cleanup: 原厂错误、端口重置参数、保留。dio_gate: 传输类型、是否准入、启动模式。
dio_spawn: 是否无线、是否启动成功、errno。child_event: 原厂通知类型、原厂状态、SI 返回码。
'''.encode('utf-8'),
        })
        files['checksums.txt'] = ''.join(f'{sha(data)} {name}\n' for name, data in sorted(files.items())).encode('ascii')
        return files

    publish_bundle(output, SD, build_files)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('zig', 'qnx-sysroot', 'output'):
        parser.add_argument('--' + name, type=Path, required=True)
    args = parser.parse_args()
    build(args.zig.resolve(), args.qnx_sysroot.resolve(), args.output.resolve())
