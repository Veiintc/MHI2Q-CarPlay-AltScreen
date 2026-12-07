"""Build a temporary SD diagnostic for the P1002 v7 wireless receiver."""
import argparse
import contextlib
import io
import json
from pathlib import Path
from shutil import copytree
import struct

from build_p1002_dio_trace_sd import replace_once
from build_p1002_dio_profile import DIO_SHA256, cstring_at
from build_p1002_qnx_receiver import mov_halfword, symbol_range
from build_p1002_receiver_profile import ArmLibrary, P1002_SHA256, arm_link_target, pinned_bytes
from build_p1002_si_sd import ROOT, V7, publish_bundle, sha
from link_p1002_qnx_runtime import link_runtime_with_sdk, verify_stage

PACKAGE = 'P1002-Wireless-Receiver-Trace'
PAIRING_PACKAGE = 'P1002-Wireless-Receiver-Pairing'
MEDIA_PACKAGE = 'P1002-Wireless-Media-Trace'
FRAME_READER_PACKAGE = 'P1002-Wireless-Frame-Reader'
FEATURE_PACKAGE = 'P1002-Wireless-Feature-38'
TIMER_PACKAGE = 'P1002-Wireless-Timer-Trace'
V7_SOURCE = ROOT / 'outputs/p1002-wireless-qnx-exittrace-source-20261205'
BRIDGE = 'wireless/receiver_bridge/bridge.c'
LIBRARY = 'libdio_receiver_bridge.so'
HOOK = 'libcarplay_wireless_stock210.so'
STOCK = ROOT / 'outputs/p1002-wireless-native-baseline/libairplay.so'

START = b"""#!/bin/sh
set -eu
case "$0" in */*) here=${0%/*} ;; *) here=. ;; esac
here=$(cd "$here" && pwd)
root=/mnt/app/root/p1002-wireless
PATH=/proc/boot:/bin:/usr/bin:/usr/sbin:/sbin:/mnt/app/armle/bin:/mnt/app/armle/usr/bin:${PATH:-}
export PATH
cmp -s "$root/libdio_receiver_bridge.so" "$here/reference/libdio_receiver_bridge.so" || {
    echo 'P1002 receiver trace requires the v7 wireless bridge' >&2; exit 78;
}
[ ! -e "$root/disable_wireless" ] || { echo 'Wireless service is disabled' >&2; exit 78; }
[ ! -e /tmp/mhi2q_wifi_control.pending ] || { echo 'Radio recovery pending' >&2; exit 78; }
[ ! -e /tmp/wireless_dio_supervisor.pid ] || { echo 'Wireless trial already active or pending' >&2; exit 79; }

umask 077
H=/fs/tmpfs/p1002-rx-trace.$$
mkdir "$H"
child=
cleanup() {
    for file in dio_owner_exec mhi2q-wireless-daemon mhi2q_mdns_probe wireless_runtime wireless_dio_supervisor_bin wireless_wifi_sync.sh carplay_monitor.sh carplay_startup.sh libdio_receiver_bridge.so disable_wireless; do
        rm -f "$H/$file"
    done
    rmdir "$H"
}
stop_trial() {
    if [ -n "$child" ]; then
        kill -TERM "$child" 2>/dev/null || :
        wait "$child" || :
    fi
    exit 0
}
trap cleanup 0
trap stop_trial 1 2 15
for file in dio_owner_exec mhi2q-wireless-daemon mhi2q_mdns_probe wireless_runtime wireless_dio_supervisor_bin wireless_wifi_sync.sh; do
    [ -f "$root/$file" ] || exit 78
    ln -s "$root/$file" "$H/$file"
done
if [ -f "$root/carplay_monitor.sh" ]; then
    ln -s "$root/carplay_monitor.sh" "$H/carplay_monitor.sh"
fi
ln -s "$root/disable_wireless" "$H/disable_wireless"
ln -s "$here/carplay_startup.sh" "$H/carplay_startup.sh"
ln -s "$here/payload/libdio_receiver_bridge.so" "$H/libdio_receiver_bridge.so"
unset LD_PRELOAD MHI2Q_DIO_OWNER_CLAIMED MHI2Q_DIO_OWNER_MODE || :
unset MHI2Q_DIO_GENERATION_PUBLISHED MHI2Q_CP_SI_CONTROL MHI2Q_CP_SI_EPOCH || :
export H MHI2Q_CP_CONFIG="$root/wireless_carplay.env"
export OWNER_FILE=/mnt/persist/.mhi2q_dio_generation
export MHI2Q_DIO_OWNER_LOCK=/mnt/persist/.mhi2q_dio_owner.lock
export MHI2Q_DIO_WIRED_PRIORITY_LOCK=/mnt/persist/.mhi2q_dio_wired_priority.lock
export MHI2Q_REQUIRE_BRIDGE_QUIESCE=1
[ -r "$MHI2Q_CP_CONFIG" ] || exit 78
/bin/sh "$root/wireless_dio_supervisor.sh" &
child=$!
wait "$child"
"""


def trace_bridge(source):
    before = 'static uint8_t bridge_start(uint32_t generation)'
    original, tail = source.split(before, 1)
    body, rest = tail.split('static uint8_t bridge_stop(', 1)
    original = replace_once(original, '    if (status == 0 && mhi2q_probe_manager() && __progname &&', '''    if (regtype && strcmp(regtype, "_airplay._tcp.") == 0) {
        bridge_log("AirPlay mDNS registration status", status);
#ifndef MHI2Q_BRIDGE_STOCK_QEMU
        bridge_log("AirPlay mDNS includes pairing id", bonjour_has_pairing_identity(txt_record, txt_length));
#endif
    }
    if (status == 0 && mhi2q_probe_manager() && __progname &&''')
    original += '''static uint8_t start_not_ready(const char *condition, int waited)
{
    bridge_log(condition, waited);
    return MHI2Q_RBR_NOT_READY;
}

'''
    checks = (
        'START receiver quiesced', 'START active property handoff not ready',
        'START active receiver check failed', 'START manager unavailable',
        'START SI transport not initialized', 'START server resume failed',
        'START server restart failed', 'START waiting for SI server',
        'START posting initial event failed',
    )
    prefix, _ = body.split('    for (attempt = 0; attempt < 60; ++attempt) {', 1)
    sites = prefix.split('return MHI2Q_RBR_NOT_READY;')
    if len(sites) != len(checks) + 1:
        raise ValueError('Unexpected early bridge readiness paths')
    prefix = ''.join(f'{site}return start_not_ready("{check}", 0);' for site, check in zip(sites, checks)) + sites[-1]
    loop = '''    const char *waiting = "START receiver timeout";
    for (attempt = 0; attempt < 60; ++attempt) {
        if (mhi2q_probe_manager() != manager)
            return start_not_ready("START manager changed", attempt);
#ifdef MHI2Q_BRIDGE_PROPERTY_HANDOFF
        if (!mhi2q_property_handoff_ready())
            waiting = "START property handoff not ready";
        else
#endif
        if (!hook_ready())
            waiting = "START receiver hook not ready";
        else if (mhi2q_probe_airplay_bonjour_port() != AIRPLAY_PORT)
            waiting = "START expected mDNS port not registered";
        else if (mhi2q_probe_airplay_bonjour_successes() <=
                 (need_fresh_bonjour ? previous_bonjour : 0))
            waiting = "START expected fresh mDNS registration missing";
        else if (!probe_info())
            waiting = "START receiver info failed";
        else {
            bridge_log("AirPlay /info ready on port", AIRPLAY_PORT);
            active_generation = generation;
            active = 1;
            return MHI2Q_RBR_OK;
        }
        usleep(100000);
    }
    return start_not_ready(waiting, attempt);
}

'''
    return original + before + prefix + loop + 'static uint8_t bridge_stop(' + rest


def expect_feature_38_omitted(source):
    source = replace_once(source,
        '#ifdef MHI2Q_BRIDGE_STOCK210\n'
        '#define REQUIRED_FEATURES ((UINT64_C(1) << 37) | (UINT64_C(1) << 38))',
        '#ifdef MHI2Q_BRIDGE_STOCK210\n'
        '#define REQUIRED_FEATURES (UINT64_C(1) << 37)\n'
        '#define UNEXPECTED_FEATURES (UINT64_C(1) << 38)')
    return replace_once(source,
        '        return (be_integer(body + value_offset + 1, integer_length) &\n'
        '                REQUIRED_FEATURES) == REQUIRED_FEATURES;',
        '        return (be_integer(body + value_offset + 1, integer_length) &\n'
        '                (REQUIRED_FEATURES | UNEXPECTED_FEATURES)) == REQUIRED_FEATURES;')


def trace_media_session(source, preserve_frame_reader=False):
    marker = '#ifndef MHI2Q_BRIDGE_STOCK_QEMU\nstatic int bonjour_has_pairing_identity'
    wrappers = r'''static void media_log(const char *label, int value)
{
    static unsigned int entries;
    if (__sync_fetch_and_add(&entries, 1) < 40)
        bridge_log(label, value);
}

static int media_symbol_owned_by(void *symbol, const char *library)
{
    Dl_info owner = {0};
    if (!symbol || !dladdr(symbol, &owner) || !owner.dli_fname)
        return 0;
    const char *name = strrchr(owner.dli_fname, '/');
    return strcmp(name ? name + 1 : owner.dli_fname, library) == 0;
}

static void *media_original(const char *symbol, const char *stage)
{
    void *original = dlsym(RTLD_NEXT, symbol);
    if (media_symbol_owned_by(original, "libairplay.so")) {
        media_log(stage, 1);
        return original;
    }
    /* dio_manager already depends on libairplay.so. Keep that mapping and
     * obtain the original export from its own handle if NEXT cannot see it. */
    void *library = dlopen("/mnt/app/eso/lib/libairplay.so", RTLD_NOW | RTLD_NOLOAD);
    if (!library)
        library = dlopen("libairplay.so", RTLD_NOW | RTLD_NOLOAD);
    original = library ? dlsym(library, symbol) : NULL;
    if (!media_symbol_owned_by(original, "libairplay.so"))
        original = NULL;
    if (library)
        dlclose(library);
    media_log(stage, original ? 2 : 0);
    return original;
}

int AirPlayReceiverSessionSetup(void *session, void *request, void **response)
{
    typedef int (*setup_fn)(void *, void *, void **);
    setup_fn real = (setup_fn)media_original("AirPlayReceiverSessionSetup", "media session setup provider");
    if (!real)
        return -1;
    int result = real(session, request, response);
    media_log("media session setup result", result);
    return result;
}

int AirPlayReceiverSessionStart(void *session, const void *info)
{
    typedef int (*start_fn)(void *, const void *);
    start_fn real = (start_fn)media_original("AirPlayReceiverSessionStart", "media session start provider");
    if (!real)
        return -1;
    int result = real(session, info);
    media_log("media session start result", result);
    return result;
}

int ScreenStreamStart(void *stream)
{
    typedef int (*start_fn)(void *);
    start_fn real = (start_fn)media_original("ScreenStreamStart", "media screen stream provider");
    if (!real)
        return -1;
    int result = real(stream);
    media_log("media screen stream start result", result);
    return result;
}

int AirPlayReceiverSessionScreen_ProcessFrames(void *stream, void *socket, int timeout)
{
    typedef int (*frames_fn)(void *, void *, int);
    frames_fn real = (frames_fn)media_original("AirPlayReceiverSessionScreen_ProcessFrames", "media screen frame provider");
    if (!real)
        return -1;
    int result = real(stream, socket, timeout);
    media_log("media screen frame loop result", result);
    return result;
}

'''
    if preserve_frame_reader:
        # Keep the diagnostic out of the frame interposition chain. Inspect the
        # default binding at screen startup without wrapping the frame loop.
        wrappers, _ = wrappers.split('int AirPlayReceiverSessionScreen_ProcessFrames(', 1)
        wrappers = replace_once(wrappers,
            '    media_log("media screen stream start result", result);', r'''    media_log("media screen stream start result", result);
    if (result == 0) {
        void *frames = dlsym(RTLD_DEFAULT, "AirPlayReceiverSessionScreen_ProcessFrames");
        int provider = 0;
        if (media_symbol_owned_by(frames, "libcarplay_wireless_stock210.so"))
            provider = 2;
        else if (media_symbol_owned_by(frames, "libairplay.so"))
            provider = 1;
        media_log("media screen frame binding", provider);
    }''')
    source = replace_once(source, marker, wrappers + marker)
    return replace_once(source,
        '            bridge_log("active media defers stop", 1);',
        '            bridge_log("active media defers stop", 1);\n'
        '            media_log("media observation flags", hook_control(mhi2q_probe_airplay_server(), 4));')


def trace_native_timers(source):
    wrappers = r'''/* P1002 CDIOManager creates the session and iAP2 timers at 0x15b7a8
 * and 0x15b7d4. The constructor at 0x162b2c stores the callback and
 * manager context at offsets 4 and 8. The capture bridge gives us the
 * constructed manager before posting the first StartAirPlay event. */
#define P1002_SESSION_TIMER_CALLBACK 0x0015599cu
#define P1002_IAP2_TIMER_CALLBACK 0x001555d0u

static void trace_session_timeout(void *context)
{
    static unsigned int count;
    if (__sync_fetch_and_add(&count, 1) < 4)
        bridge_log("native session startup timeout", 1);
    ((void (*)(void *))P1002_SESSION_TIMER_CALLBACK)(context);
}

static void trace_iap2_timeout(void *context)
{
    static unsigned int count;
    if (__sync_fetch_and_add(&count, 1) < 4)
        bridge_log("native iAP2 connection timeout", 1);
    ((void (*)(void *))P1002_IAP2_TIMER_CALLBACK)(context);
}

static int trace_timer(void *manager, size_t offset, uintptr_t original,
                       void (*observe)(void *))
{
    uintptr_t *timer = *(uintptr_t **)((uint8_t *)manager + offset);
    if (!timer || ((uintptr_t)timer & 3u) || timer[2] != (uintptr_t)manager)
        return 0;
    return __sync_bool_compare_and_swap(&timer[1], original, (uintptr_t)observe);
}

static void trace_manager_timers(void *manager)
{
    int session = trace_timer(manager, 0x1e8u, P1002_SESSION_TIMER_CALLBACK,
                              trace_session_timeout);
    int iap2 = trace_timer(manager, 0x1ecu, P1002_IAP2_TIMER_CALLBACK,
                           trace_iap2_timeout);
    bridge_log("native session startup timer traced", session);
    bridge_log("native iAP2 connection timer traced", iap2);
}

'''
    entry = 'void mhi2q_bridge_on_manager(void *manager)'
    source = replace_once(source, entry, wrappers + entry)
    before_worker = '    if (pthread_create(&worker, NULL, serve_loop, NULL) == 0)'
    return replace_once(source, before_worker, '    trace_manager_timers(manager);\n' + before_worker)


def pairing_trial_files(manifest, omit_feature_38=False):
    stock = ArmLibrary(pinned_bytes(STOCK, P1002_SHA256))
    # Follow the P1002 srcvers call's literal loads and ARM PLT relocation.
    call = 0x210d0
    r4_base = (0x20f48 + stock.executable_words(0x21470, 1)[0]) & 0xffffffff
    key = (r4_base + stock.executable_words(0x21498, 1)[0]) & 0xffffffff
    value = (r4_base + stock.executable_words(0x2149c, 1)[0]) & 0xffffffff
    words = stock.executable_words(0x210b8, 7)
    if (words[:-1] != (0xe59f13d8, 0xe1a00005, 0xe59f33d4, 0xe3a02006,
                       0xe0841001, 0xe0843003)
            or stock.plt_import(arm_link_target(call, words[-1])) != 'TXTRecordSetValue'
            or cstring_at(stock, key) != 'srcvers' or cstring_at(stock, value) != '210.81'):
        raise ValueError('Unexpected stock P1002 AirPlay advertisement call')

    ref = f'lib/{HOOK}'
    original = pinned_bytes(V7 / ref, manifest[ref]['sha256'])
    hook = ArmLibrary(original)
    address, offset, _ = symbol_range(hook, 'TXTRecordSetValue')
    guard = hook.executable_words(address + 0x5c, 4)
    if guard[:3] != (0xe1a0000a, 0xe30111cc, 0xe3401002):
        raise ValueError('Unexpected stock210 TXT call-site guard')
    if arm_link_target(address + 0x68, guard[3]) != symbol_range(hook, 'cp210_callsite')[0]:
        raise ValueError('Unexpected stock210 call-site check target')
    return_address = call + 4
    if return_address >> 16 != 2:
        raise ValueError('P1002 return address requires a wider change')
    patch = struct.pack('<I', mov_halfword(guard[1], return_address & 0xffff))
    position = offset + 0x60
    patches = {'pairing-callsite.word': (position, patch)}
    if omit_feature_38:
        address, offset, size = symbol_range(hook, 'AirPlayGetFeatures')
        if size < 0x60 or hook.executable_words(address + 0x54, 3) != (
                0xe1a06004, 0xe3857060, 0xeafffff4):
            raise ValueError('Unexpected stock210 wireless feature mask')
        # The getter and the /info dictionary writer independently add high-word
        # bits 5 and 6. Keep bit 5 and all low-word logic at both sites.
        patches['feature-38.word'] = (offset + 0x58, struct.pack('<I', 0xe3857020))
        address, offset, size = symbol_range(hook, 'cp_advertisement_info')
        if size < 0x46c or hook.executable_words(address + 0x45c, 4) != (
                0xe1a02006, 0xe3873060, 0xe1a01005, 0xe1a00009):
            raise ValueError('Unexpected stock210 /info feature mask')
        patches['info-feature-38.word'] = (offset + 0x460, struct.pack('<I', 0xe3873020))
    fixed = bytearray(original)
    for position, patch in patches.values():
        fixed[position:position + len(patch)] = patch
    apply_patches = '\n'.join(
        f'dd if="$here/payload/{name}" of="$temporary" bs=1 seek={position} conv=notrunc 2>/dev/null'
        for name, (position, _) in patches.items())
    prepare = f'''#!/bin/sh
set -eu
case "$0" in */*) here=${{0%/*}} ;; *) here=. ;; esac
here=$(cd "$here" && pwd)
root=/mnt/app/root/p1002-wireless
PATH=/proc/boot:/bin:/usr/bin:/mnt/app/armle/bin:/mnt/app/armle/usr/bin:${{PATH:-}}
export PATH
source="$root/{HOOK}"
output="$here/payload/{HOOK}"
expected_source={sha(original)}
expected_output={sha(fixed)}
check_hash() {{
    info=$(openssl dgst -sha256 "$1") || return 1
    [ "${{info##* }}" = "$2" ]
}}
if [ -f "$output" ] && check_hash "$output" "$expected_output"; then exit 0; fi
check_hash "$source" "$expected_source" || {{ echo 'Expected installed v7 wireless hook' >&2; exit 78; }}
temporary="$output.new.$$"
trap 'rm -f "$temporary"' 0
trap 'exit 1' 1 2 15
cp "$source" "$temporary"
{apply_patches}
check_hash "$temporary" "$expected_output" || {{ echo 'Pairing trial hook readback failed' >&2; exit 78; }}
mv -f "$temporary" "$output"
'''
    return {'PREPARE.sh': prepare.encode('ascii'),
            **{f'payload/{name}': patch for name, (_, patch) in patches.items()}}


def build(zig, sdk, destination, retarget_advertisement=False, trace_media=False, trace_timers=False,
          preserve_frame_reader=False, omit_feature_38=False):
    preserve_frame_reader = preserve_frame_reader or omit_feature_38
    trace_media = trace_media or trace_timers or preserve_frame_reader
    retarget_advertisement = retarget_advertisement or trace_media
    source_manifest = verify_stage(V7_SOURCE)
    manifest = json.loads((V7 / 'manifest.json').read_text())['files']

    def make_files(work):
        stage = work / 'stage'
        copytree(V7_SOURCE, stage)
        bridge = stage / BRIDGE
        source = trace_bridge(bridge.read_text(encoding='ascii'))
        if omit_feature_38:
            source = expect_feature_38_omitted(source)
        if trace_media:
            source = trace_media_session(source, preserve_frame_reader)
        if trace_timers:
            source = trace_native_timers(source)
        patched = source.encode('ascii')
        bridge.write_bytes(patched)
        source_manifest['files'][BRIDGE] = sha(patched)
        (stage / 'build-inputs.json').write_text(json.dumps(source_manifest, indent=2) + '\n', encoding='ascii')
        with contextlib.redirect_stdout(io.StringIO()):
            link_runtime_with_sdk(stage, work / 'linked', zig, sdk)
        launcher_path = 'integration/carplay_startup.sh'
        launcher = pinned_bytes(V7 / launcher_path, manifest[launcher_path]['sha256']).decode('ascii')
        launcher = replace_once(launcher, 'H=/mnt/app/root/p1002-wireless\nexport H', '''[ "${MHI2Q_DIO_OWNER_MODE:-}" = wireless ] || exit 78
root=/mnt/app/root/p1002-wireless
[ -n "${H:-}" ] || exit 78
export H''')
        for installed in ('libcarplay_wireless_stock210.so', 'libcarplay_wireless_apac.so'):
            launcher = launcher.replace(f'$H/{installed}', f'$root/{installed}')
        start = START
        if retarget_advertisement:
            start = start.replace(b'umask 077\n', b'umask 077\n/bin/sh "$here/PREPARE.sh"\n')
            start = start.replace(b'libdio_receiver_bridge.so disable_wireless; do',
                                  b'libdio_receiver_bridge.so libcarplay_wireless_stock210.so disable_wireless; do')
            start = start.replace(b'unset LD_PRELOAD',
                                  b'ln -s "$here/payload/libcarplay_wireless_stock210.so" "$H/libcarplay_wireless_stock210.so"\nunset LD_PRELOAD', 1)
            launcher = launcher.replace(f'$root/{HOOK}', f'$H/{HOOK}')
        if trace_timers:
            review_dio = ROOT / 'outputs/p1002-wireless-native-baseline/dio_manager'
            pinned_bytes(review_dio, DIO_SHA256)
            guard = f'''dio_hash=$(openssl dgst -sha256 /mnt/app/eso/bin/apps/dio_manager) || exit 78
[ "${{dio_hash##* }}" = {DIO_SHA256} ] || {{
    echo 'Native timer trace needs the reviewed P1002 dio_manager' >&2; exit 78;
}}
'''
            start = start.replace(b'umask 077\n', guard.encode('ascii') + b'umask 077\n', 1)
        reference = f'lib/{LIBRARY}'
        files = {
            'START.sh': start,
            'carplay_startup.sh': launcher.encode('ascii'),
            f'payload/{LIBRARY}': (work / 'linked' / LIBRARY).read_bytes(),
            f'reference/{LIBRARY}': pinned_bytes(V7 / reference, manifest[reference]['sha256']),
            'LICENSE': (V7_SOURCE / 'LICENSE').read_bytes(),
            'NOTICE.md': (V7_SOURCE / 'NOTICE.md').read_bytes(),
            'README.txt': '''从车机 SD 启动的 v7 无线接收器诊断。保持 MMI 停车，拔掉 iPhone USB。
从 SSH 执行本目录 START.sh，采集标准错误。不会写入 MMI 安装目录。
握手结果只记录状态和次数，不记录配对标识。结束时向 START.sh 进程发送 TERM。
'''.encode('utf-8'),
        }
        if retarget_advertisement:
            files.update(pairing_trial_files(manifest, omit_feature_38))
            files['README.txt'] += '无线库由已安装 v7 拷贝到 SD，仅改写广播配对标识的原厂调用点。\n'.encode('utf-8')
        if trace_media:
            files['README.txt'] += '附加媒体会话、屏幕启动和帧处理状态记录，每个接收器进程最多 40 条。\n'.encode('utf-8')
        if preserve_frame_reader:
            files['README.txt'] += ('保留 v7 无线读帧函数，屏幕启动时记录符号查找结果。'
                                    'frame binding=2 为 v7，1 为原厂，0 为未识别。\n').encode('utf-8')
        if omit_feature_38:
            files['README.txt'] += '无线 Features 对照要求第 37 位开启、第 38 位关闭。\n'.encode('utf-8')
        if trace_timers:
            files['README.txt'] += '附加两处 P1002 原厂超时回调记录，各最多 4 条，超时逻辑按原厂执行。\n'.encode('utf-8')
        files['checksums.txt'] = ''.join(f'{sha(data)} {name}\n' for name, data in sorted(files.items())).encode('ascii')
        return files

    if omit_feature_38:
        package = FEATURE_PACKAGE
    elif preserve_frame_reader:
        package = FRAME_READER_PACKAGE
    elif trace_timers:
        package = TIMER_PACKAGE
    elif trace_media:
        package = MEDIA_PACKAGE
    elif retarget_advertisement:
        package = PAIRING_PACKAGE
    else:
        package = PACKAGE
    publish_bundle(destination, package, make_files)


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ('zig', 'qnx-sysroot', 'output'):
        cli.add_argument('--' + name, type=Path, required=True)
    cli.add_argument('--retarget-advertisement', action='store_true')
    cli.add_argument('--trace-media', action='store_true')
    observation = cli.add_mutually_exclusive_group()
    observation.add_argument('--trace-timers', action='store_true')
    observation.add_argument('--preserve-wireless-frame-reader', action='store_true')
    observation.add_argument('--omit-wireless-feature-38', action='store_true')
    args = cli.parse_args()
    build(args.zig.resolve(), args.qnx_sysroot.resolve(), args.output.resolve(),
          args.retarget_advertisement, args.trace_media, args.trace_timers,
          args.preserve_wireless_frame_reader, args.omit_wireless_feature_38)