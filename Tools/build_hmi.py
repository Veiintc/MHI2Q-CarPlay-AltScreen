#!/usr/bin/env python3
"""Build the vehicle Java 1.2 JAR from source, baseline and OEM API classpath.

Windows uses WSL's Java 17+ for ECJ and Windows JDK 8 for the two ASM tools.
The compile-only OEM jar and phone stubs are never copied into the vehicle JAR.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import zipfile


def linux_path(path):
    """Convert a host Path for WSL. Args: path. Returns POSIX absolute text."""
    value = str(Path(path).resolve())
    if os.name == 'nt':
        return '/mnt/'+value[0].lower()+value[2:].replace('\\','/')
    return value


def ecj_command(args, sources, argfile, classpath, classes):
    """Prepare the same ECJ invocation for WSL or a local Java 17 runtime."""
    native = args.ecj_java is not None
    path = (lambda value: str(Path(value).resolve())) if native else linux_path
    delimiter = os.pathsep if native else ':'
    argfile.write_text('\n'.join('"' + path(source).replace('\\', '/') + '"' for source in sources),
                       encoding='utf-8')
    java = str(args.ecj_java.resolve()) if native else 'java'
    command = [java, '-jar', path(args.ecj), '-source', '1.3', '-target', '1.2',
               '-nowarn', '-encoding', 'UTF-8', '-bootclasspath', path(args.jdk8 / 'jre/lib/rt.jar'),
               '-classpath', delimiter.join(path(entry) for entry in classpath),
               '-d', path(classes), '@' + path(argfile)]
    if os.name == 'nt' and not native:
        return ['wsl', '-d', args.distro, '--'] + command
    return command


def run(command, cwd=None):
    """Run one checked build stage. Args: argv/cwd. Returns nothing."""
    subprocess.run([str(arg) for arg in command], cwd=cwd, check=True)


def build(args):
    """Compile and assemble the deployable JAR.

    Args: parsed arguments with stock_jar, ecj, jdk8, output and distro.
    Returns: output JAR Path after class-version and exclusion checks.
    """
    root = Path(__file__).resolve().parents[1]
    hmi = root/'Toolbox/carplay_alt_screen/hmi'
    args.output = args.output.resolve()
    for needed in (args.stock_jar, args.ecj, args.jdk8/'jre/lib/rt.jar'):
        if not needed.is_file():
            raise FileNotFoundError(needed)
    java8 = args.jdk8/'bin'/('java.exe' if os.name=='nt' else 'java')
    javac8 = args.jdk8/'bin'/('javac.exe' if os.name=='nt' else 'javac')
    baseline = hmi/'vendor/carplay_hook-wheel-v25.jar'
    tools = {'NativeRouteStateJarPatch','RgiRefreshJarPatch'}
    sources = sorted(p for p in (hmi/'src').rglob('*.java') if p.stem not in tools)
    stubs = sorted((hmi/'build-stubs').rglob('*.java'))
    stubs.append(hmi/'stubs/de/audi/tghu/navi/app/cluster/BAPDistanceFormatter.java')
    assert len(stubs)==3, 'compile-only stub list changed; review descriptors'
    with tempfile.TemporaryDirectory(prefix='hmi-build-', dir=root/'outputs') as temporary:
        work = Path(temporary)
        classes, patch_classes = work/'classes', work/'patch-tools'
        classes.mkdir(); patch_classes.mkdir()
        argfile = work/'sources.txt'
        run(ecj_command(args, sources + stubs, argfile, (baseline, args.stock_jar), classes))
        run([javac8,'-XDignore.symbol.file','-d',patch_classes]+
            [hmi/'src/com/luka/carplay/cluster'/(name+'.java') for name in sorted(tools)])
        with zipfile.ZipFile(baseline) as z:
            contents = {i.filename:z.read(i) for i in z.infolist() if not i.is_dir()}
        originals = {
            'NativeRouteStateJarPatch': 'de/audi/tghu/navi/app/command/DSIResponseContainer.class',
            'RgiRefreshJarPatch':'de/audi/tghu/fwhmi/DisplayManagerMIB2High.class',
        }
        with zipfile.ZipFile(args.stock_jar) as stock:
            for tool, name in originals.items():
                source, target = work/(tool+'-input.class'), work/(tool+'-output.class')
                source.write_bytes(contents[name] if name in contents else stock.read(name))
                run([java8,'-cp',patch_classes,'com.luka.carplay.cluster.'+tool,source,target])
                contents[name] = target.read_bytes()
        # Drop superseded anonymous/inner classes before overlaying their source.
        prefixes = [p.relative_to(hmi/'src').with_suffix('').as_posix() for p in sources]
        for name in list(contents):
            if any(name==prefix+'.class' or name.startswith(prefix+'$') for prefix in prefixes):
                del contents[name]
        for path in classes.rglob('*.class'):
            name=path.relative_to(classes).as_posix()
            if any(name==prefix+'.class' or name.startswith(prefix+'$') for prefix in prefixes):
                contents[name] = path.read_bytes()
        for path in (hmi/'resources').rglob('*'):
            if path.is_file():
                contents[path.relative_to(hmi/'resources').as_posix()]=path.read_bytes()
        for name,data in contents.items():
            if name.endswith('.class'):
                if data[:4]!=b'\xca\xfe\xba\xbe' or struct.unpack('>H',data[6:8])[0]!=46:
                    raise ValueError('non-Java-1.2 class: '+name)
                if any(tool in name for tool in tools):
                    raise ValueError('build tool leaked into JAR: '+name)
        for stub in stubs:
            relative=stub.relative_to(hmi/'build-stubs') if 'build-stubs' in stub.parts else stub.relative_to(hmi/'stubs')
            if relative.with_suffix('.class').as_posix() in contents:
                raise ValueError('compile-only API stub leaked into JAR: '+str(relative))
        for path in (hmi/'resources').rglob('*'):
            if path.is_file(): contents[path.relative_to(hmi/'resources').as_posix()] = path.read_bytes()
        for name in list(contents):
            if name.upper().endswith(('.SF','.RSA','.DSA')): del contents[name]
        for name, value in contents.items():
            if name.endswith('.class'):
                assert value[:4]==b'\xca\xfe\xba\xbe' and struct.unpack('>H',value[6:8])[0]==46, name
                assert not any(tool in name for tool in tools), name
        assert not any(name.startswith('de/audi/atip/interapp/combi/bap/phone/data/') for name in contents)
        args.output.parent.mkdir(parents=True, exist_ok=True)
        target = work/'vehicle.jar'
        with zipfile.ZipFile(target,'w',zipfile.ZIP_DEFLATED,compresslevel=9) as z:
            for name in sorted(contents):
                info=zipfile.ZipInfo(name,(1980,1,1,0,0,0));info.compress_type=zipfile.ZIP_DEFLATED
                info.external_attr=0o100644<<16;z.writestr(info,contents[name])
        shutil.copyfile(target,args.output)
    report={'class_major':46,'classes':sum(n.endswith('.class') for n in contents),
            'source_files':len(sources),'compile_only_stubs':len(stubs),'stub_classes_shipped':0,
            'sha256':hashlib.sha256(args.output.read_bytes()).hexdigest(),
            'stock_classpath_sha256':hashlib.sha256(args.stock_jar.read_bytes()).hexdigest(),
            'vehicle_validation':'PENDING'}
    args.output.with_suffix('.build.json').write_text(json.dumps(report,indent=2)+'\n',encoding='utf-8')
    print('HMI_SOURCE_BUILD=PASS',json.dumps(report))
    return args.output


def main():
    """Parse build prerequisites and run. No args. Returns nothing on success."""
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--stock-jar',type=Path,required=True)
    parser.add_argument('--ecj',type=Path,required=True)
    parser.add_argument('--jdk8',type=Path,required=True)
    parser.add_argument('--ecj-java', type=Path, help='local Java 17+ executable for ECJ')
    parser.add_argument('--distro',default='Ubuntu')
    parser.add_argument('--output',type=Path,default=Path('outputs/v41-analysis/ported-hmi-build/carplay_hook-basevideo3.jar'))
    args=parser.parse_args();Path('outputs').mkdir(exist_ok=True);build(args)


if __name__=='__main__': main()
