"""Build a direct-from-v7 SI trial with bounded launcher, lock and receiver tracing."""
import argparse
import json
from pathlib import Path

from build_p1002_receiver_profile import pinned_bytes
from build_p1002_si_sd import ROOT, RUNTIME, V7, native_binary, publish_bundle, sha
from build_p1002_si_trace_sd import R2

SD = 'P1002-Wireless-DIO-Trace-r6'
R3 = ROOT / 'outputs/p1002-wireless-si-trace-sd-20261207-r3/P1002-Wireless-SI-Trace-r3'
NATIVE_SOURCE = ROOT / 'outputs/p1002-wireless-native-baseline/qnx-runtime-source'
TRACE_SH = '''
p1002_dio_mark() {
    [ "${MHI2Q_P1002_DIO_TRACE:-0}" = 1 ] || return 0
    p1002_dio_path=/tmp/p1002-r6-dio.$(($$ % 16))
    [ -f "$p1002_dio_path" ] && [ ! -L "$p1002_dio_path" ] || return 0
    echo "$$ $1 ${2:-0}" 2>/dev/null >> "$p1002_dio_path" || :
}
'''


TRACE_EXEC_SH = '''p1002_dio_exec() {
    p1002_dio_mode=$1
    shift
    if [ "${MHI2Q_P1002_DIO_TRACE:-0}" = 1 ] &&
        ! ( : <&9 ) 2>/dev/null && ( : >&2 ); then
        # Preserve the original stderr for the owner. Its first action restores it.
        # Keeping this descriptor open across exec catches shell and loader failures.
        export MHI2Q_P1002_DIO_EXEC_STDERR=1
        exec "$H/dio_owner_exec" "$p1002_dio_mode" "$H/carplay_startup.sh" "$@" 9>&2 2>> "$p1002_dio_path"
    fi
    exec "$H/dio_owner_exec" "$p1002_dio_mode" "$H/carplay_startup.sh" "$@"
}
'''


def replace_once(text, before, after):
    if text.count(before) != 1:
        raise ValueError(f'Expected one pinned edit site for {before!r}')
    return text.replace(before, after, 1)


def launcher_trace(launcher):
    edits = (
        ('child_mode=${MHI2Q_DIO_OWNER_MODE:-}\n', '''child_mode=${MHI2Q_DIO_OWNER_MODE:-}
''' + TRACE_SH + TRACE_EXEC_SH + '''unset MHI2Q_P1002_DIO_TRACE MHI2Q_P1002_DIO_EXEC_STDERR || :
p1002_dio_path=/tmp/p1002-r6-dio.$(($$ % 16))
if (umask 077; rm -f "$p1002_dio_path" && set -C && : > "$p1002_dio_path") 2>/dev/null; then
    export MHI2Q_P1002_DIO_TRACE=1
    case "$child_mode" in
        wireless) p1002_dio_mark launcher_wireless ;;
        wired|'') p1002_dio_mark launcher_wired ;;
        *) p1002_dio_mark launcher_invalid ;;
    esac
fi
'''),
        ('[ -n "${MHI2Q_CP_SI_LINK:-}" ] && [ -n "${MHI2Q_CP_SI_PARENT_PID:-}" ] || exit 78',
         '[ -n "${MHI2Q_CP_SI_LINK:-}" ] && [ -n "${MHI2Q_CP_SI_PARENT_PID:-}" ] || { p1002_dio_mark missing_si_fields; exit 78; }'),
        ('case "${MHI2Q_CP_SI_STATE_SOCKET:-}" in /*) ;; *) exit 78 ;; esac',
         'case "${MHI2Q_CP_SI_STATE_SOCKET:-}" in /*) ;; *) p1002_dio_mark invalid_si_socket; exit 78 ;; esac'),
        ('[ -r "$H/wireless_carplay.env" ] || exit 78',
         '[ -r "$H/wireless_carplay.env" ] || { p1002_dio_mark missing_wireless_config; exit 78; }'),
        ('. "$H/wireless_carplay.env" || exit 78',
         'p1002_dio_mark load_wireless_config\n        . "$H/wireless_carplay.env" || { p1002_dio_mark bad_wireless_config; exit 78; }'),
        ('        exec "$H/dio_owner_exec" wireless "$H/carplay_startup.sh" "$@"',
         '        p1002_dio_mark exec_owner_wireless\n        p1002_dio_exec wireless "$@"'),
        ('        exec "$H/dio_owner_exec" wired "$H/carplay_startup.sh" "$@"',
         '        p1002_dio_mark exec_owner_wired\n        p1002_dio_exec wired "$@"'),
    )
    return edit(launcher, edits)


def receiver_trace(startup):
    edits = (
        ('export H\n', 'export H\n' + TRACE_SH + 'p1002_dio_mark receiver_script_enter\n'),
        ("    echo '[p1002-dio] owner lock was not claimed' >&2", "    p1002_dio_mark owner_marker_missing\n    echo '[p1002-dio] owner lock was not claimed' >&2"),
        ('[ "${MHI2Q_DIO_GENERATION_PUBLISHED:-}" = 1 ] || exit 78',
         '[ "${MHI2Q_DIO_GENERATION_PUBLISHED:-}" = 1 ] || { p1002_dio_mark generation_marker_missing; exit 78; }'),
        ('[ "${MHI2Q_CP_RECEIVER:-}" = stock210 ] || exit 78',
         '[ "${MHI2Q_CP_RECEIVER:-}" = stock210 ] || { p1002_dio_mark receiver_mode_invalid; exit 78; }'),
        ('[ -r "$H/libcarplay_wireless_apac.so" ] || exit 78',
         '[ -r "$H/libcarplay_wireless_apac.so" ] || { p1002_dio_mark receiver_library_missing; exit 78; }'),
        ('export LD_PRELOAD\n', 'p1002_dio_mark exec_receiver\nunset MHI2Q_P1002_DIO_TRACE || :\nexport LD_PRELOAD\n'),
    )
    return edit(startup, edits)


def edit(source, edits):
    text = source.decode('ascii')
    for before, after in edits:
        text = replace_once(text, before, after)
    return text.encode('ascii')


def traced_owner(zig, sdk, work):
    expected = json.loads((NATIVE_SOURCE / 'build-inputs.json').read_text())['files']
    source = 'wireless/integration/dio_owner_exec.c'
    for relative in (source, 'wireless/integration/bridge_quiesce.h', 'wireless/receiver_bridge/protocol.h'):
        out = work / relative
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_bytes(pinned_bytes(NATIVE_SOURCE / relative, expected[relative]))
    (work / source).with_name('p1002_dio_launch_trace.h').write_bytes((ROOT / 'Tools/p1002_dio_launch_trace.h').read_bytes())
    edits = (
        ('#include "bridge_quiesce.h"', '#include "bridge_quiesce.h"\n#include "p1002_dio_launch_trace.h"'),
        ('    if (argc == 2 && strcmp(argv[1], "--check-locks") == 0) {',
         '''    const char *capture_stderr = getenv("MHI2Q_P1002_DIO_EXEC_STDERR");
    if (capture_stderr && !strcmp(capture_stderr, "1")) {
        if (dup2(9, STDERR_FILENO) < 0) {
            p1002_dio_trace("owner_stderr_restore_failed", errno);
            return EXIT_OWNER_FAILURE;
        }
        close(9);
        if (unsetenv("MHI2Q_P1002_DIO_EXEC_STDERR") != 0) {
            p1002_dio_trace("owner_stderr_unset_failed", errno);
            return EXIT_OWNER_FAILURE;
        }
    }
    if (argc == 2 && strcmp(argv[1], "--check-locks") == 0) {'''),
        ('    int priority_fd = open_lock(priority_name);', '    p1002_dio_trace("owner_enter", 0);\n    int priority_fd = open_lock(priority_name);'),
        ('        perror("dio_owner_exec open lock");', '        p1002_dio_trace("owner_open_failed", errno);\n        perror("dio_owner_exec open lock");'),
        ('    if (status != 0) {', '    if (status != 0) {\n        p1002_dio_trace("owner_claim_failed", status);'),
        ('    if (setenv("MHI2Q_DIO_OWNER_CLAIMED"', '    p1002_dio_trace("owner_claimed", 0);\n    if (setenv("MHI2Q_DIO_OWNER_CLAIMED"'),
        ('        perror("dio_owner_exec setenv");', '        p1002_dio_trace("owner_setenv_failed", errno);\n        perror("dio_owner_exec setenv");'),
        ('        perror("dio_owner_exec publish generation");', '        p1002_dio_trace("owner_publish_failed", errno);\n        perror("dio_owner_exec publish generation");'),
        ('    execv(argv[2], argv + 2);', '    p1002_dio_trace("owner_exec_receiver_script", 0);\n    execv(argv[2], argv + 2);\n    p1002_dio_trace("owner_exec_failed", errno);'),
    )
    src = work / source
    src.write_bytes(edit(src.read_bytes(), edits))
    return native_binary(zig, sdk, work, 'dio_owner_exec', ('-l:libsocket.so.3',),
                         source=src, defines=('-DMHI2Q_REQUIRE_QUIESCE_ALWAYS',))


def checksums(directory):
    return {name: digest for digest, name in (line.split(' ', 1) for line in (directory / 'checksums.txt').read_text().splitlines())}


def build(zig, sdk, output):
    r2_manifest = json.loads((R2 / 'manifest.json').read_text())['files']
    r3_manifest = checksums(R3)
    base_manifest = checksums(V7)

    def build_files(work):
        def r3_file(name):
            return pinned_bytes(R3 / name, r3_manifest[name])

        files = {name: pinned_bytes(R2 / name, digest) for name, digest in r2_manifest.items()}
        script = files['integration/install_si_trial.sh'].decode('ascii')
        mapping = f'payload/dio_owner_exec {RUNTIME}/dio_owner_exec reference/dio_owner_exec 755\n'
        mapping += f'payload/carplay_startup.sh {RUNTIME}/carplay_startup.sh reference/carplay_startup.sh 755\n'
        script = replace_once(script, f'payload/si_startup /mnt/app/eso/bin/apps/smartphone_integrator reference/smartphone_integrator 755\nMAP',
                              f'payload/si_startup /mnt/app/eso/bin/apps/smartphone_integrator reference/smartphone_integrator 755\n{mapping}MAP')
        startup = pinned_bytes(V7 / 'integration/carplay_startup.sh', base_manifest['integration/carplay_startup.sh'])
        files.update({
            'reference/carplay_startup.sh': startup,
            'payload/carplay_startup.sh': receiver_trace(startup),
            'reference/dio_owner_exec': pinned_bytes(V7 / 'bin/dio_owner_exec', base_manifest['bin/dio_owner_exec']),
            'payload/dio_owner_exec': traced_owner(zig, sdk, work),
            'payload/p1002_wired_launcher.sh': launcher_trace(files['payload/p1002_wired_launcher.sh']),
            'payload/libsi_adapter.so': r3_file('payload/libsi_adapter.so'),
            'payload/si_trace_reader': r3_file('payload/si_trace_reader'),
            'COLLECT-SI.sh': r3_file('COLLECT-SI.sh'),
            'integration/install_si_trial.sh': script.replace('P1002 SI trial:', 'P1002 DIO trace r6:').encode('ascii'),
            'COLLECT-DIO.sh': b'''#!/bin/sh
for file in /tmp/p1002-r6-dio.[0-9] /tmp/p1002-r6-dio.1[0-5]; do
    [ -f "$file" ] && [ ! -L "$file" ] || continue
    head -n 24 "$file"
done
''',
            'README.txt': '''P1002 / MU1002 无线 CarPlay DIO 启动诊断 r6

适用于已回退到无线 v7 的车机。通过车机现有 SSH 从 SD 依次执行 PREFLIGHT.sh 和 INSTALL.sh。
安装后停车重启 MMI，先验证有线出图并读取 COLLECT-DIO.sh 和 COLLECT-SI.sh。确认有线正常后，拔掉 iPhone USB，再执行 START.sh 测试无线。
每行包含子进程 PID、阶段和状态。若 owner 未能执行，固定槽也记录 shell 或加载器的启动错误。进入 owner 后立即恢复原 stderr。日志最多保留 16 个固定槽。START.sh 保留前一次有线启动日志。
RESTORE.sh 直接回退到 v7，执行后重启 MMI。
'''.encode('utf-8'),
        })
        manifest = {'target': 'MHI2Q_CN_AUG22_P1002', 'requires': 'installed wireless v7', 'vehicle_validated': False,
                    'files': {name: sha(data) for name, data in sorted(files.items())}}
        files['manifest.json'] = (json.dumps(manifest, indent=2) + '\n').encode('ascii')
        files['checksums.txt'] = ''.join(f'{sha(data)} {name}\n' for name, data in sorted(files.items())).encode('ascii')
        return files

    publish_bundle(output, SD, build_files)


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    for option in ('zig', 'qnx-sysroot', 'output'):
        cli.add_argument('--' + option, type=Path, required=True)
    args = cli.parse_args()
    build(args.zig.resolve(), args.qnx_sysroot.resolve(), args.output.resolve())
