#!/usr/bin/env python3
"""Build a review-only P1002 cursor binding using exact OEM bytecode injection."""
import argparse
import hashlib
import json
import os
import re
from pathlib import Path
import subprocess
import zipfile

from build_hmi import ecj_command
from verify_hmi import class_api

OEM = (
    'de/audi/kbd/hmi/KeyInputListener.class',
    'de/audi/app/terminalmode/dsi/carplay/DSICarplaySafeProxy.class',
    'de/audi/tghu/terminalmode/hmi/evohigh/TerminalModeScreenBag1.class',
    'de/audi/kbd/dsi/KbdHandler.class',
    'de/esolutions/fw/comm/dsi/keypanel/impl/DSIKeyPanelReplyService.class',
    'de/audi/kbd/hmi/KeyBoardManagerImpl.class',
)
PINNED = 'a89b22aa495b410c46e5c2941c6f18cfa8933c00616ea0135bca047b01f95bd1'


def sha(path):
    """Hash one input/output. Parameters: path. Returns: SHA-256 text."""
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run(command, log):
    """Run a checked bounded build step. Parameters: argv/log stream. Returns: none."""
    log.write('COMMAND ' + json.dumps([str(p) for p in command]) + '\n'); log.flush()
    subprocess.run([str(p) for p in command], stdout=log, stderr=subprocess.STDOUT,
                   timeout=120, check=True)


def build(args):
    """Compile, patch and check a review JAR. Parameters: parsed paths. Returns: evidence report."""
    root = Path(__file__).resolve().parents[1]
    stock, output = args.stock_jar.resolve(), args.output.resolve()
    menu_hmi = args.menu_hmi.resolve()
    if output.exists():
        raise ValueError('output must be new')
    if sha(stock) != PINNED:
        raise ValueError('requires the reviewed historical P1002 conversion')
    menu_hmi_sha = sha(menu_hmi)
    source_root = root / 'TouchCursor/src/com/veintc/carplay/touchcursor'
    sources = sorted(p for p in source_root.glob('*.java') if p.name != 'P1002TouchCursorState.java')
    tests = [root / 'Tools/tests' / name for name in (
        'P1002CursorBindingTest.java', 'WhiteDotTest.java')]
    gesture_test = root / 'Tools/tests/PadGesturesTest.java'
    service_test = root / 'Tools/tests/P1002CursorServiceTest.java'
    contract_test = root / 'Tools/tests/P1002CursorPatchContractTest.java'
    view_test = root / 'Tools/tests/CursorDotViewLifecycleTest.java'
    keyboard_test = root / 'Tools/tests/P1002KeyboardReplayTest.java'
    pipeline_test = root / 'Tools/tests/P1002CursorPipelineTest.java'
    mode_test = root / 'Tools/tests/P1002KeyboardModeTest.java'
    source_test = root / 'Tools/tests/P1002InputSourceTest.java'
    render_test = root / 'Tools/tests/P1002CursorRenderTest.java'
    patcher = root / 'Tools/P1002TouchCursorPatch.java'
    tracked = sources + tests + [gesture_test, service_test, view_test, keyboard_test, pipeline_test, mode_test, source_test, render_test, contract_test, patcher, Path(__file__).resolve()]
    before = {p.relative_to(root).as_posix(): sha(p) for p in tracked}
    output.mkdir(parents=True); classes = output / 'classes'; classes.mkdir()
    patched = output / 'patched'; patched.mkdir()
    host = output / 'host'; host.mkdir()
    argfile = output / 'sources.txt'
    java = args.jdk8 / 'bin' / ('java.exe' if os.name == 'nt' else 'java')
    javac = args.jdk8 / 'bin' / ('javac.exe' if os.name == 'nt' else 'javac')
    with (output / 'build.log').open('w') as log:
        run(ecj_command(args, sources + tests, argfile, (menu_hmi, stock), classes), log)
        run([javac, '-XDignore.symbol.file', '-d', host, patcher], log)
        run([java, '-cp', host, 'P1002TouchCursorPatch', stock, patched], log)
        run([javac, '-XDignore.symbol.file', '-cp', host, '-d', host, contract_test], log)
        run([java, '-cp', host, 'P1002CursorPatchContractTest', stock, patched], log)
        classpath = os.pathsep.join(str(p) for p in (patched, classes, stock, menu_hmi))
        run([javac, '-encoding', 'UTF-8', '-cp', classpath, '-d', host, gesture_test], log)
        run([java, '-Xverify:all', '-cp', str(host) + os.pathsep + classpath, 'PadGesturesTest'], log)
        run([java, '-Xverify:all', '-cp', classpath, 'P1002CursorBindingTest'], log)
        run([java, '-Xverify:all', '-cp', classpath, 'WhiteDotTest', output / 'white-dot.rgba'], log)
        run([javac, '-XDignore.symbol.file', '-encoding', 'UTF-8', '-cp', classpath,
             '-d', host, service_test], log)
        run([java, '-Xverify:all', '-cp', str(host) + os.pathsep + classpath,
             'com.veintc.carplay.touchcursor.P1002CursorServiceTest'], log)
        run([javac, '-XDignore.symbol.file', '-encoding', 'UTF-8', '-cp', classpath,
             '-d', host, view_test], log)
        run([java, '-Xverify:all', '-cp', str(host) + os.pathsep + classpath,
             'CursorDotViewLifecycleTest'], log)
        run([javac, '-XDignore.symbol.file', '-encoding', 'UTF-8', '-cp', str(host) + os.pathsep + classpath,
             '-d', host, keyboard_test, pipeline_test, mode_test, source_test, render_test], log)
        for name in ('P1002KeyboardReplayTest', 'P1002CursorPipelineTest', 'P1002KeyboardModeTest', 'P1002InputSourceTest', 'P1002CursorRenderTest'):
            run([java, '-Xverify:all', '-cp', str(host) + os.pathsep + classpath, name], log)
    build_log = (output / 'build.log').read_text(errors='replace')
    method_counts = re.findall(r'P1002_CURSOR_UNTOUCHED_METHODS_PASS count=(\d+) modified=(\d+)', build_log)
    if len(method_counts) != 1 or int(method_counts[0][1]) != 12:
        raise ValueError('missing method-preservation evidence')
    for marker in ('P1002_CURSOR_PATCHED_CLASSES=6 HOOKS=16', 'PadGesturesTest PASS', 'P1002_CURSOR_BINDING_HOST_PASS',
                   'P1002_CURSOR_SERVICE_GENERATION_PASS', 'P1002_CURSOR_MENU_SESSION_PASS',
                   'P1002_DOT_VIEW_LIFECYCLE_HOST_PASS',
                   'P1002_OEM_KEYBOARD_REPLAY_PASS', 'P1002_CURSOR_OEM_PIPELINE_PASS', 'P1002_TOUCHPAD_OFF_REPLAY_PASS',
                   'P1002_CURSOR_OEM_MODE_PASS',
                   'P1002_CURSOR_OEM_SOURCE_QUEUE_PASS', 'P1002_INPUT_SOURCE_SCOPE_PASS', 'P1002_CURSOR_OEM_RENDER_PASS',
                   'WHITE_DOT_GEOMETRY_PASS'):
        if build_log.count(marker) != 1:
            raise ValueError('missing or ambiguous host result: ' + marker)
    with zipfile.ZipFile(stock) as archive:
        originals = {name: archive.read(name) for name in OEM}
    contents = {p.relative_to(classes).as_posix(): p.read_bytes()
                for p in (classes / 'com/veintc/carplay/touchcursor').rglob('*.class')}
    if not contents or any(class_api(data)['major'] != 46 for data in contents.values()):
        raise ValueError('runtime sources must compile to Java 1.2')
    for name, original in originals.items():
        changed = (patched / name).read_bytes()
        a, b = class_api(original), class_api(changed)
        if b['major'] != 46:
            raise ValueError('OEM overlay must also be Java 1.2: ' + name)
        for key in ('access', 'super', 'interfaces', 'members', 'major'):
            if a[key] != b[key]:
                raise ValueError('OEM declaration changed: ' + name + ' ' + key)
        contents[name] = changed
    if set(p.relative_to(patched).as_posix() for p in patched.rglob('*.class')) != set(OEM):
        raise ValueError('unexpected OEM replacement')
    jar = output / 'P1002-WhiteDot-Binding-Review.jar'
    with zipfile.ZipFile(jar, 'w', zipfile.ZIP_DEFLATED) as archive:
        for name, data in sorted(contents.items()):
            info = zipfile.ZipInfo(name, (1980, 1, 1, 0, 0, 0)); info.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(info, data)
    if (before != {p.relative_to(root).as_posix(): sha(p) for p in tracked}
            or sha(stock) != PINNED or sha(menu_hmi) != menu_hmi_sha):
        raise ValueError('build inputs changed')
    report = {'schema': 'p1002-cursor-binding-review-v4', 'source_sha256': before,
              'stock_sha256': PINNED, 'jar_sha256': sha(jar), 'menu_hmi_sha256': menu_hmi_sha,
              'oem_classes': {name: hashlib.sha256(data).hexdigest() for name, data in originals.items()},
              'oem_declarations_preserved': True, 'main_screen_id': 3200000,
              'runtime_switch': 'touchpad.mode off/swipe/dot, applied on CarPlay start',
              'diagnostic_override': 'p1002.touchcursor=true|false',
              'host_gesture_geometry_dispatch_checks': 'PASS',
              'oem_hook_count': 16,
              'oem_untouched_methods_equal': int(method_counts[0][0]),
              'host_view_lifecycle': 'PASS with EAL test doubles; native EAL untested',
              'oem_input_pipeline_host': 'PASS through the KeyPanel reply service, stock KbdListener and queued HMI events',
              'touchpad_off_host': 'PASS with pad-9 and AB3, stock rotary input, OEM page passthrough and reconnect',
              'oem_keyboard_mode_host': 'PASS with captured KbdHandler and DSI endpoint double',
              'oem_raw_source_queue_host': 'PASS with captured raw DSI producers and queued event identity',
              'source_scope_isolation_host': 'PASS nested, exception, concurrent, disabled and single-use cases',
              'runtime_class_major': 46,
              'existing_altscreen_classes_replaced': False,
              'native_eal_rendering_tested': False, 'key_source_provenance_verified': False,
              'key_source_provenance_host_verified': True,
              'vehicle_tested': False, 'installable': False,
              'files_sha256': {p.relative_to(output).as_posix(): sha(p)
                               for p in output.rglob('*') if p.is_file()}}
    (output / 'build-report.json').write_text(json.dumps(report, indent=2) + '\n')
    return report


def main():
    """Build explicit review output. Parameters: CLI. Returns: none."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--stock-jar', type=Path, required=True)
    parser.add_argument('--menu-hmi', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--ecj', type=Path, required=True)
    parser.add_argument('--jdk8', type=Path, required=True)
    parser.add_argument('--ecj-java', type=Path, help='local Java 17+ executable for ECJ')
    parser.add_argument('--distro', default='Ubuntu')
    args = parser.parse_args()
    report = build(args)
    print(json.dumps({key: report[key] for key in ('jar_sha256', 'host_gesture_geometry_dispatch_checks', 'installable')}))


if __name__ == '__main__':
    main()
