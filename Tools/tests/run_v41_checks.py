#!/usr/bin/env python3
"""Run host-only port regressions without mounting or installing vehicle files."""
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / 'outputs/v41-analysis/state-host'
SRC = ROOT / 'Toolbox/carplay_alt_screen'


def linux(path):
    """Convert path to an absolute WSL/native path. Returns a string."""
    value = Path(path).resolve().as_posix()
    return '/mnt/' + value[0].lower() + value[2:] if re.match(r'^[A-Za-z]:/', value) else value


def run(args):
    """Execute checked Linux argv through WSL when needed. Returns stdout text."""
    cmd = (['wsl', '-d', 'Ubuntu', '--'] if os.name == 'nt' else []) + list(map(str, args))
    result = subprocess.run(cmd, cwd=ROOT, text=True, encoding='utf-8', errors='replace',
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if result.returncode:
        raise RuntimeError(str(cmd) + '\n' + result.stdout)
    return result.stdout


def shell_tests(work):
    """Resolve four config modules in work only. Returns number of shell files checked."""
    files = sorted((ROOT/'Toolbox').rglob('*.sh'))
    # Batch syntax checks without running installer, mount, restore or boot code.
    syntax = work/'syntax.sh'
    syntax.write_text('for file do sh -n "$file" || exit; done\n', encoding='utf-8', newline='\n')
    run(['sh', linux(syntax)] + [linux(p) for p in files])
    framework = SRC/'mirror_display/release/altscreen_config.sh'
    tmp = work/'tmp'; tmp.mkdir()
    env = ['env', 'ALT111_RUNTIME_DIR=' + linux(work), 'ALT111_MIRROR_TMP_ROOT=' + linux(tmp),
           'sh', linux(framework), 'resolve']

    def resolve(text):
        """Write test INI text, resolve, return four complete state dictionaries."""
        (work/'config.ini').write_text(text, encoding='utf-8')
        log = run(env)
        state = {}
        for name in ('screen', 'card', 'rgi', 'siri'):
            lines = (work/'state'/(name+'.conf')).read_text().splitlines()
            assert lines[-1] == 'eof=1', (name, lines)
            state[name] = dict(line.split('=', 1) for line in lines)
        (OUT/'shell-last.log').write_text(log, encoding='utf-8')
        return state

    state = resolve('')
    assert state['screen']['resolution'] == '1440x455' and state['screen']['fps'] == '30'
    assert state['card']['enable'] == 'on' and state['rgi']['mode'] == 'off'
    assert state['siri']['short_press'] == 'on'
    state = resolve('[second_screen]\nresolution=2880X910\nfps=99\ncard=no\ncard_position=right\n'
                    '[siri]\nshort_press=off\n[rgi]\nenable=yes\nblack_frame=off\nopacity=0.35\n')
    assert state['screen']['resolution'] == '2880x910' and state['screen']['fps'] == '60'
    assert state['card']['enable'] == 'off' and state['card']['position'] == 'right'
    assert state['rgi']['mode'] == 'builtin_noframe' and state['rgi']['opacity'] == '0.350'
    assert state['siri']['short_press'] == 'off'
    state = resolve('[second_screen]\ncard=off\ncard_position=right\nfps=60\n'
                    '[card]\nenable=on\nposition=top\n[screen]\nfps=7\nresolution=1600x900\nphysical_size=200x200\n')
    assert state['card']['enable'] == 'on' and state['card']['position'] == 'top'
    assert state['screen']['fps'] == '7' and state['screen']['resolution'] == '1440x455'
    assert state['screen']['physical_size'] == '200x75'
    packs = work/'RGI'; packs.mkdir()
    for name, fmt, enabled in [('a-disabled', 2, 'off'), ('b-glass', 2, 'on'), ('c-kdk', 1, 'on')]:
        folder = packs/name; folder.mkdir()
        (folder/'manifest.ini').write_text(f'[pack]\nid={name}\nformat={fmt}\nenabled={enabled}\n')
    state = resolve('[rgi]\nenable=off\n[card]\nenable=off\n')
    assert state['rgi']['mode'] == 'pack_glass' and state['rgi']['kdk_window'] == 'hide'
    assert state['rgi']['pack'].endswith('/b-glass') and state['card']['enable'] == 'off'
    return len(files)


def main():
    """Compile instrumented tests and run shell fixtures. No args; returns nothing."""
    OUT.mkdir(parents=True, exist_ok=True)
    common = ['-g', '-O1', '-fno-omit-frame-pointer', '-fsanitize=address,undefined', '-Wall', '-Wextra', '-Werror']
    with tempfile.TemporaryDirectory(prefix='v41-', dir=OUT) as temp:
        work = Path(temp)
        state = work/'state-fixture'; state.mkdir()
        builds = [
            ('state', 'clang', ['-std=gnu99', '-I'+linux(SRC/'src'), linux(ROOT/'Tools/tests/v41_state_test.c'), linux(SRC/'src/alt_config.c')]),
            ('veil', 'clang++', ['-std=c++11', '-I'+linux(SRC/'mirror_display/src'), linux(ROOT/'Tools/tests/v41_veil_test.cpp')]),
            ('server', 'clang', ['-std=gnu99', '-I'+linux(SRC/'rgi_renderer/src'), '-I'+linux(SRC/'rgi_renderer/common'), linux(ROOT/'Tools/tests/v41_server_test.c')]),
            ('view-area', 'clang', ['-std=gnu99', '-ffunction-sections', '-fdata-sections',
                                  '-Wl,--gc-sections', linux(ROOT/'Tools/tests/v41_view_area_test.c')]),
        ]
        for name, compiler, args in builds:
            binary = work/name
            run([compiler] + common + args + ['-o', linux(binary)])
            print(run([linux(binary)] + ([linux(state)] if name == 'state' else [])), end='')
        shell_work = work/'runtime'; shell_work.mkdir()
        count = shell_tests(shell_work)
    report = {'config_hmi_canvas': 'PASS', 'sport_veil': 'PASS', 'transport': 'PASS',
              'layout_refresh_ack_and_fresh_frame': 'PASS',
              'shell_config': 'PASS', 'shell_syntax_files': count, 'sanitizers': ['ASan', 'UBSan'],
              'vehicle_validation': 'PENDING'}
    (OUT/'report.json').write_text(json.dumps(report, indent=2)+'\n', encoding='utf-8')
    print('V41_HOST_CHECKS=PASS', json.dumps(report))


if __name__ == '__main__':
    main()
