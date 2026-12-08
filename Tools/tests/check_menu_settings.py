"""Verify menu persistence, config modules and native P1002 widgets off vehicle."""
import argparse
from pathlib import Path
import os
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
PY_WORK = ROOT / 'outputs/menu-settings-v1'
JDK = Path('C:/Program Files/Eclipse Adoptium/jdk-8.0.504.1-hotspot/bin')


def linux(path):
    """Convert host path. Parameters: Path. Returns: WSL absolute path."""
    path = Path(path).resolve().as_posix()
    return '/mnt/' + path[0].lower() + path[2:]


def main():
    """Run isolated shell/JVM integration checks. Parameters: none. Returns: none."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('hmi_jar', type=Path)
    parser.add_argument('--stock-jar', type=Path,
                        default=ROOT / 'outputs/p1002-lsd-backup-20261122/lsd.jar',
                        help='Stock HMI classpath JAR from the target firmware')
    parser.add_argument('--cursor-menu', action='store_true')
    parser.add_argument('--jdk8', type=Path, default=JDK.parent)
    parser.add_argument('--bash', type=Path, help='local Git Bash executable')
    args = parser.parse_args()
    if not args.stock_jar.is_file():
        parser.error('provide the stock HMI classpath JAR with --stock-jar')
    java = args.jdk8 / 'bin'
    PY_WORK.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=PY_WORK, prefix='checks-') as temporary:
        work = Path(temporary)
        (work/'tmp').mkdir()
        config = work/'config.ini'
        config.write_text('[card]\nenable=true\nposition=top\n[screen]\nfps=7\n[rgi]\nenable=true\n', encoding='utf8')
        original = config.read_bytes()
        script = ROOT/'Toolbox/carplay_alt_screen/mirror_display/release/altscreen_config.sh'
        env = ['wsl', '-d', 'Ubuntu', '--', 'env', 'ALT111_RUNTIME_DIR='+linux(work),
               'ALT111_MIRROR_TMP_ROOT='+linux(work/'tmp'), 'sh', linux(script)]
        if args.bash:
            env = [str(args.bash), '-c',
                   'export ALT111_RUNTIME_DIR="$1" ALT111_MIRROR_TMP_ROOT="$2"; shift 2; exec sh "$@"',
                   'check-menu-settings', work.as_posix(), (work/'tmp').as_posix(), script.as_posix()]

        def run(*args, success=True):
            """Run the real helper. Parameters: CLI arguments/expected success. Returns: result."""
            result = subprocess.run(env+list(args), capture_output=True, text=True)
            assert (result.returncode == 0) == success, (args, result.stdout, result.stderr)
            return result

        run('menu-set', 'card.enable', 'false')
        run('menu-set', 'screen.fps', '25')
        run('menu-set', 'touchpad.touchpoint', 'true')
        assert 'touchpad.touchpoint=true' in (work/'menu.ini').read_text()
        run('menu-set', 'touchpad.touchpoint', 'false')
        assert [line for line in (work/'menu.ini').read_text().splitlines()
                if line.startswith('touchpad.touchpoint=')] == ['touchpad.touchpoint=false']
        for mode in ('off', 'swipe', 'dot'):
            run('menu-set', 'touchpad.mode', mode)
            assert [line for line in (work/'menu.ini').read_text().splitlines()
                    if line.startswith('touchpad.mode=')] == [f'touchpad.mode={mode}']
        for setting in ('true', 'false'):
            run('menu-set', 'console_keys.enable', setting)
            assert [line for line in (work/'menu.ini').read_text().splitlines()
                    if line.startswith('console_keys.enable=')] == [f'console_keys.enable={setting}']
        for key, values in (('screen.cluster_maps', ('true', 'false')),
                            ('rgi.maneuver_preview', ('next', 'follow_road')),
                            ('connection.wireless', ('true', 'false')),
                            ('connection.usb', ('true', 'false')),
                            ('connection.disconnect_bluetooth', ('true', 'false'))):
            for value in values:
                run('menu-set', key, value)
                assert [line for line in (work/'menu.ini').read_text().splitlines()
                        if line.startswith(key+'=')] == [f'{key}={value}']
            run('menu-set', key, 'invalid', success=False)
        run('resolve')
        assert 'enable=off' in (work/'state/card.conf').read_text()
        assert 'position=top' in (work/'state/card.conf').read_text()
        assert 'fps=25' in (work/'state/screen.conf').read_text()
        assert config.read_bytes() == original
        for layout in ('classic_big', 'classic_small', 'sport_big', 'sport_small'):
            for axis, value in (('dx', '-100'), ('dy', '95')):
                key = f'rgi.layout.{layout}.{axis}'
                run('menu-set', key, value)
                assert f'{key}={value}' in (work/'menu.ini').read_text().splitlines()
        saved = (work/'menu.ini').read_bytes()
        for value in ('-105', '6', '105', '05', '5.0'):
            run('menu-set', 'rgi.layout.classic_big.dx', value, success=False)
        run('menu-set', 'rgi.layout.unknown.dx', '5', success=False)
        run('menu-set', 'screen.fps', '$(touch /tmp/should-not-exist)', success=False)
        run('menu-set', '../../escape', 'true', success=False)
        run('menu-set', 'touchpad.touchpoint', 'invalid', success=False)
        run('menu-set', 'touchpad.mode', 'invalid', success=False)
        run('menu-set', 'console_keys.enable', 'invalid', success=False)
        assert (work/'menu.ini').read_bytes() == saved
        (work/'tmp/altscreen_menu.write.lock').write_text('locked', encoding='ascii')
        run('menu-set', 'card.enable', 'true', success=False)
        (work/'tmp/altscreen_menu.write.lock').unlink()
        run('menu-reset'); run('resolve')
        assert not (work/'menu.ini').exists()
        assert 'fps=7' in (work/'state/screen.conf').read_text()
        assert 'enable=on' in (work/'state/card.conf').read_text()
        assert config.read_bytes() == original
        print('MENU_PERSISTENCE=PASS per-key override/reset, invalid input and concurrent writer rejection; SD/base unchanged')
        cp = os.pathsep.join(map(str, (args.hmi_jar.resolve(), args.stock_jar.resolve())))
        subprocess.run([str(java/'javac.exe'), '-encoding', 'UTF-8', '-cp', cp, '-d', str(work),
                        str(ROOT/'Tools/tests/CarPlaySettingsTest.java')], check=True)
        subprocess.run([str(java/'java.exe'), '-Xverify:all', '-cp', str(work)+os.pathsep+cp,
                        'com.luka.carplay.settings.CarPlaySettingsTest', str(work),
                        str(args.cursor_menu).lower()], check=True)


if __name__ == '__main__':
    main()
