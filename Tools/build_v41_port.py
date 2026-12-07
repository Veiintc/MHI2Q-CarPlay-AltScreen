#!/usr/bin/env python3
"""Build, check and package the V4.1 Fix2 source port; never install on a vehicle."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import zipfile
from sd_package_contract import installer_metadata, verify_preflight

ROOT = Path(__file__).resolve().parents[1]
BASE = 'Toolbox/carplay_alt_screen/'
CORE = {
    'hook': BASE+'universal/libcarplay_altscreen.so',
    'mirror': BASE+'mirror_display/release/carplay-alt111-mirror-display',
    'native': BASE+'rgi_meta/libcarplay_rgi_meta.so',
    'renderer': BASE+'rgi_renderer/release/maneuver_render',
    'hmi': BASE+'hmi/carplay_hook-basevideo3.jar',
}
LABEL = 'V4.1 Fix2 Source Port SportFix1'


def sha(path):
    """Hash file path. Parameter: existing Path. Returns: SHA-256 hex string."""
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write(path, value):
    """Save UTF-8/LF text. Parameters: path, text. Returns: nothing."""
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(value, encoding='utf-8', newline='\n')


def json_write(path, value):
    """Save structured evidence. Parameters: path, JSON value. Returns: nothing."""
    write(path, json.dumps(value, ensure_ascii=False, indent=2)+'\n')


def linux(path):
    """Convert a host path for WSL. Parameter: Path. Returns: absolute POSIX path."""
    value = Path(path).resolve().as_posix()
    return '/mnt/'+value[0].lower()+value[2:] if os.name == 'nt' else value


def run(command, log, cwd=ROOT):
    """Execute a checked stage. Parameters: argv, log path, cwd. Returns: stdout."""
    print('RUN', log.name, flush=True)
    result = subprocess.run([str(v) for v in command], cwd=cwd, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, encoding='utf-8', errors='replace')
    write(log, result.stdout)
    if result.returncode:
        print(result.stdout[-12000:])
        raise RuntimeError('Stage failed: '+log.name)
    print('\n'.join(result.stdout.splitlines()[-2:]), flush=True)
    return result.stdout


def cksum(data):
    """Compute POSIX cksum. Parameter: bytes. Returns: unsigned 32-bit CRC."""
    table = []
    for index in range(256):
        value = index << 24
        for _ in range(8):
            value = ((value << 1) ^ (0x04c11db7 if value & 0x80000000 else 0)) & 0xffffffff
        table.append(value)
    crc = 0
    for byte in data:
        crc = ((crc << 8) & 0xffffffff) ^ table[((crc >> 24) ^ byte) & 255]
    length = len(data)
    while length:
        crc = ((crc << 8) & 0xffffffff) ^ table[((crc >> 24) ^ length) & 255]
        length >>= 8
    return (~crc) & 0xffffffff


def manifest(folder, files, name='SHA256SUMS'):
    """Write hashes relative to folder. Parameters: root/files/name. Returns: nothing."""
    write(folder/name, ''.join(sha(path)+'  '+path.relative_to(folder).as_posix()+'\n'
                              for path in sorted(files) if path.is_file()))


def elf_check(path, exports=None, *, shared=False, extra_needed=()):
    """Inspect ARM/QNX ELF and optional exports. Parameters: file/map. Returns: metadata."""
    data = path.read_bytes()
    header = struct.unpack_from('<16sHHIIIIIHHHHHH', data)
    assert data[:7] == b'\x7fELF\x01\x01\x01' and header[2] == 40, path
    sections = [struct.unpack_from('<IIIIIIIIII', data, header[6]+i*header[11])
                for i in range(header[12])]
    names, needed, undefined, public, weak_undefined = {}, [], [], [], []
    for section in sections:
        if section[1] != 11:
            continue
        linked = sections[section[6]]
        strings = data[linked[4]:linked[4]+linked[5]]
        names[section[6]] = strings
        for offset in range(section[4], section[4]+section[5], section[9]):
            name, value, size, info, other, index = struct.unpack_from('<IIIBBH', data, offset)
            symbol = strings[name:strings.find(b'\0', name)].decode('ascii')
            if info >> 4 not in (1, 2) or not symbol:
                continue
            (undefined if index == 0 else public).append(symbol)
            if index == 0 and info >> 4 == 2:
                weak_undefined.append(symbol)
    for section in sections:
        if section[1] == 6:
            linked = sections[section[6]]
            strings = data[linked[4]:linked[4]+linked[5]]
            for offset in range(section[4], section[4]+section[5], 8):
                tag, value = struct.unpack_from('<II', data, offset)
                if tag == 1:
                    needed.append(strings[value:strings.find(b'\0', value)].decode('ascii'))
    assert needed and all(n in extra_needed or re.fullmatch(r'lib(?:c|m|socket|z|screen|EGL|GLESv2)\.so\.\d+', n)
                          for n in needed), (path, needed)
    # GCC's C startup objects include optional __cxa_finalize from the C runtime.
    # That weak CRT hook does not require a C++ standard library.
    assert not any(re.search(r'emutls|__cxa|gxx_personality|^_ZSt', n) for n in undefined
                   if n != '__cxa_finalize' or n not in weak_undefined), path
    if exports:
        part = exports.read_text().split('global:')[1].split('local:')[0]
        expected = sorted(re.findall(r'^\s*([^#\s;]+)\s*;', part, re.MULTILINE))
        assert sorted(public) == expected, (path, sorted(public), expected)
    elif shared:
        assert header[1] == 3, path
    else:
        assert b'/usr/lib/ldqnx.so.2\0' in data, path
    return {'bytes': len(data), 'sha256': sha(path), 'needed': sorted(needed),
            'exports': sorted(public), 'undefined': sorted(undefined),
            'weak_undefined': sorted(weak_undefined), 'architecture': 'ELF32_ARM_LE'}


def metadata(artifacts, checks, source_digest):
    """Publish built core and truthful metadata. Parameters: outputs/checks/source hash. Returns: nothing."""
    for kind, relative in CORE.items():
        dst = ROOT/relative
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(artifacts[kind], dst)
    for kind, relative in CORE.items():
        target = (ROOT/relative).parent
        text = ('release='+LABEL+'\ncomponent='+kind+'\n'
                'origin=LOCAL_SOURCE_REBUILD\nvehicle_validation=PENDING\n'
                'pixel_equivalence=NOT_ESTABLISHED\nsource_inputs_sha256='+source_digest+'\n'
                'binary_sha256='+sha(ROOT/relative)+'\n')
        if kind == 'hook':
            text += 'install_policy=UNIVERSAL_ONLY_DYNAMIC_RELOCATION_FAIL_OPEN\n'
        if kind == 'hmi':
            text += ('class_major=46\ncompile_only_stubs_shipped=0\n'
                     'inherited_baseline=hmi/vendor/carplay_hook-wheel-v25.jar\n'
                     'note=Changed classes rebuilt; unchanged baseline classes retained.\n')
        if kind == 'mirror':
            text += 'logo_sha256='+sha(ROOT/(BASE+'mirror_display/assets/logo.rgba'))+'\n'
        if kind in ('hmi', 'mirror'):
            text = installer_metadata(text, kind, ROOT/relative)
        write(target/'BUILD_INFO.txt', text)
        manifest(target, [p for p in target.iterdir() if p.is_file() and p.name != 'SHA256SUMS'])


def source_files():
    """Collect publishable source inputs via Git. Parameters: none. Returns: relative paths."""
    result = subprocess.check_output(['git','ls-files','--cached','--others','--exclude-standard','-z'], cwd=ROOT)
    return sorted({Path(p.decode('utf-8')) for p in result.split(b'\0') if p and (ROOT/os.fsdecode(p)).is_file()})


def zip_folder(folder, path):
    """Archive a package with executable modes. Parameters: source/destination. Returns: nothing."""
    with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for file in sorted(folder.rglob('*')):
            if not file.is_file():
                continue
            name = file.relative_to(folder).as_posix()
            info = zipfile.ZipInfo(name, (1980,1,1,0,0,0))
            info.compress_type = zipfile.ZIP_DEFLATED
            executable = file.suffix == '.sh' or name in CORE.values() and file.suffix != '.jar'
            info.external_attr = (0o100755 if executable else 0o100644) << 16
            archive.writestr(info, file.read_bytes())
    with zipfile.ZipFile(path, 'r') as archive:
        assert archive.testzip() is None


def package(args, out, checks, inputs):
    """Assemble runtime from source and Toolbox base. Parameters: CLI/output/evidence/inputs. Returns: nothing."""
    card = out/'sdcard'
    card.mkdir()
    lineage = {}
    # The base provides generic Toolbox apps/menus, not the five ported programs.
    for folder in ('Custom', 'Toolbox'):
        for path in sorted((args.distribution/folder).rglob('*')):
            if not path.is_file():
                continue
            rel = path.relative_to(args.distribution).as_posix()
            if rel.startswith(BASE):
                continue
            target = card/rel
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(path, target)
            lineage[rel] = 'DISTRIBUTION_TOOLBOX_BASE'
    runtime = []
    for folder in ('Toolbox/scripts', 'Toolbox/GEM', 'RGI'):
        runtime += [p for p in (ROOT/folder).rglob('*') if p.is_file()]
    for folder in ('hmi','universal','rgi_meta','mirror_display/release','rgi_renderer/release'):
        runtime += [p for p in (ROOT/BASE/folder).iterdir() if p.is_file()]
    runtime += [p for p in (ROOT/BASE).iterdir() if p.is_file()]
    runtime += [ROOT/name for name in ('config.ini','metainfo2.txt','配置文件修改器.html','FAQ.md',
                                      'README.md','README_EN.md','LICENSE','LICENSE.TOOLBOX-MIT','docs/V41-PORT.md')]
    runtime = [p for p in runtime if p.suffix not in ('.java', '.c', '.h', '.o')]
    for path in sorted(set(runtime)):
        rel = path.relative_to(ROOT).as_posix()
        target = card/rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(path, target)
        lineage[rel] = 'LOCAL_REBUILD' if rel in CORE.values() else 'PROJECT_RUNTIME_OR_DOCUMENT'
    for kind, relative in CORE.items():
        assert sha(card/relative) == checks[kind]['sha256']
        assert cksum((card/relative).read_bytes()) == checks[kind]['posix_cksum']
    core_report = {'release': LABEL, 'validation': 'HOST_ONLY_VEHICLE_PENDING', 'components': checks,
                   'source_inputs': inputs, 'files': [
                       {'path': rel, 'origin': origin, 'sha256': sha(card/rel)}
                       for rel, origin in sorted(lineage.items())]}
    json_write(card/'PORT-PROVENANCE.json', core_report)
    write(card/'CKSUM-CORE.txt', ''.join(str(v['posix_cksum'])+' '+str(v['bytes'])+' '+CORE[k]+'\n'
                                        for k,v in checks.items()))
    manifest(card, [p for p in card.rglob('*') if p.is_file()], 'SHA256SUMS-SD.txt')
    # Keep source-tree runtime checksums usable without the generic Toolbox base.
    manifest(ROOT, sorted(set(runtime)), 'SHA256SUMS-SD.txt')
    for line in (card/'SHA256SUMS-SD.txt').read_text(encoding='utf-8').splitlines():
        expected, rel = line.split('  ', 1)
        assert sha(card/rel) == expected, rel
    verify_preflight(card, out/'installer-preflight.json')
    zip_folder(card, out/(LABEL.replace(' ', '-')+'-SD.zip'))
    with zipfile.ZipFile(out/'V41-source.zip', 'w', zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for relative in source_files():
            archive.write(ROOT/relative, relative.as_posix())
    with zipfile.ZipFile(out/'V41-source.zip', 'r') as archive:
        assert archive.testzip() is None
    manifest(out, list(out.glob('*.zip')))
    json_write(out/'validation.json', {'release': LABEL, 'core': checks,
                                     'host_checks': 'PASS', 'sd_hashes': 'PASS',
                                     'vehicle_validation': 'PENDING', 'pixel_equivalence': 'NOT_ESTABLISHED'})
    print('V41_SOURCE_PORT_PACKAGE=PASS', out, flush=True)


def main():
    """Parse prerequisites and run all stages. Parameters: CLI. Returns: nothing; failures abort packaging."""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--distribution', type=Path, required=True)
    parser.add_argument('--stock-jar', type=Path, required=True)
    parser.add_argument('--ecj', type=Path, required=True)
    parser.add_argument('--jdk8', type=Path, required=True)
    parser.add_argument('--output', type=Path, default=ROOT/'outputs/v41-source-port')
    parser.add_argument('--distro', default='Ubuntu')
    parser.add_argument('--image', default='qnx65-armv7-toolchain:8.5')
    args = parser.parse_args()
    for key in ('distribution','stock_jar','ecj','jdk8','output'):
        setattr(args, key, getattr(args,key).resolve())
    assert all((args.distribution/rel).is_file() for rel in CORE.values()), 'Incomplete reference distribution'
    args.output.mkdir(parents=True, exist_ok=False)
    out = args.output
    logs = out/'logs'
    logs.mkdir()
    build = out/'build'
    build.mkdir()
    prefix = ['wsl','-d',args.distro,'--'] if os.name == 'nt' else []
    py = [sys.executable, '-X', 'utf8']
    docker = prefix+['docker','run','--rm','-v',linux(ROOT)+':/work',args.image]
    def mounted(path):
        """Map project child to container. Parameter: path. Returns: /work path."""
        return '/work/'+path.relative_to(ROOT).as_posix()
    assert out.is_relative_to(ROOT), 'Output must be within the project for the Docker mount'
    run(prefix+['sh',linux(ROOT/(BASE+'src/build_qnx_arm.sh')),linux(build/'hook')],logs/'hook-build.log')
    run(docker+['sh','/work/Tools/build_logo_sidecar.sh',mounted(build/'mirror')],logs/'mirror-build.log')
    run(docker+['bash','/work/Tools/build_rgi_qnx.sh',mounted(build/'rgi')],logs/'rgi-build.log')
    hmi = build/'hmi/carplay_hook-basevideo3.jar'
    run(py+[ROOT/'Tools/build_hmi.py','--stock-jar',args.stock_jar,'--ecj',args.ecj,
            '--jdk8',args.jdk8,'--distro',args.distro,'--output',hmi],logs/'hmi-build.log')
    run(py+[ROOT/'Tools/tests/run_v41_checks.py'],logs/'host-state-tests.log')
    run(py+[ROOT/'Tools/tests/run_rgi_host.py'],logs/'host-rgi-tests.log')
    run(py+[ROOT/'Tools/tests/run_hmi_checks.py','--jar',hmi,'--stock-jar',args.stock_jar,
            '--jdk8',args.jdk8],logs/'host-hmi-tests.log')
    run(py+[ROOT/'Tools/verify_hmi.py',args.distribution/CORE['hmi'],hmi,'--output',out/'hmi-api.json'],logs/'hmi-api.log')
    artifacts = {'hook':build/'hook/libcarplay_altscreen.so',
                 'mirror':build/'mirror/carplay-alt111-mirror-display',
                 'native':build/'rgi/libcarplay_rgi_meta.so',
                 'renderer':build/'rgi/maneuver_render','hmi':hmi}
    run(py+[ROOT/'Tools/verify_embedded_logo.py',artifacts['mirror'],'--asset',
            ROOT/(BASE+'mirror_display/assets/logo_frames.z')],logs/'embedded-logo.log')
    checks = {}
    for kind,path in artifacts.items():
        exports = (ROOT/(BASE+'src/libcarplay_altscreen.map') if kind == 'hook' else
                   ROOT/(BASE+'rgi_native/src/carplay_hook.exports.map') if kind == 'native' else None)
        checks[kind] = ({'sha256':sha(path),'bytes':path.stat().st_size,'class_major':46}
                        if kind == 'hmi' else elf_check(path,exports))
        checks[kind]['posix_cksum'] = cksum(path.read_bytes())
        check = run(prefix+['cksum',linux(path)],logs/(kind+'-cksum.log'))
        assert check.split()[:2] == [str(checks[kind]['posix_cksum']),str(checks[kind]['bytes'])]
        checks[kind]['reference_sha256'] = sha(args.distribution/CORE[kind])
    inputs = [{'path':p.as_posix(),'sha256':sha(ROOT/p)} for p in source_files()
              if p.suffix in ('.c','.cpp','.h','.S','.s','.java','.py','.sh','.z','.rgba','.map')
              or p.name == 'Makefile']
    source_digest = hashlib.sha256(json.dumps(inputs,sort_keys=True).encode()).hexdigest()
    metadata(artifacts,checks,source_digest)
    package(args,out,checks,inputs)


if __name__ == '__main__':
    main()
