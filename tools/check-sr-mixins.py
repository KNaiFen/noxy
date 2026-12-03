"""Check native SR selection, Forge Mixin 0.8.5 and Photon depth on a hidden GPU context."""
from pathlib import Path
import os
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / 'versions/1.20.1-forge/build'
OUT = ROOT / 'build/sr-checks'
OUT.mkdir(parents=True, exist_ok=True)
JAVA = Path(os.environ.get('JAVA_HOME', 'C:/Program Files/Java/jdk-21')) / 'bin'
cache = Path.home() / '.gradle/caches/modules-2/files-2.1'
paths = (BUILD / 'render-check-classpath.txt').read_text().split(os.pathsep)
mixin = next((cache / 'org.spongepowered/mixin/0.8.5').rglob('mixin-0.8.5.jar'))
paths = [str(mixin) if Path(p).name.startswith('mixin-0.8.') else p for p in paths]
extras = next((cache / 'io.github.llamalad7/mixinextras-forge/0.5.4').rglob('mixinextras-forge-0.5.4.jar'))
with zipfile.ZipFile(extras) as archive:
    (OUT / 'mixinextras.jar').write_bytes(archive.read('META-INF/jars/MixinExtras-0.5.4.jar'))
paths.insert(0, str(OUT / 'mixinextras.jar'))
paths += [str(p) for p in (cache / 'org.lwjgl').glob('*/*/*/*-natives-windows.jar') if '3.3.1' in str(p)]
sr = Path(os.environ.get('SR_JAR', ROOT.parent / '.upstream/superresolution-api/superresolution-actual.jar'))
cp = os.pathsep.join([str(OUT), *paths, str(sr)])
compat = ROOT.parent.parent / 'mc-shaders/mod-sr-compat'
combined_paths = [str(compat / 'build/classes/java/main'), str(compat / 'build/resources/main')]
for group, name, version in [('org.lwjgl', 'lwjgl-vulkan', '3.3.4'), ('net.neoforged', 'bus', '8.0.5')]:
    found = next((cache / group / name / version).glob('*/*.jar'), None)
    if found is None and (cache / group / name).is_dir():
        found = next((cache / group / name).rglob(f'{name}-*.jar'), None)
    if found is None:
        with zipfile.ZipFile(sr) as archive:
            bundled = next((entry for entry in archive.namelist() if entry.startswith('META-INF/') and entry.endswith('.jar') and Path(entry).name.startswith(f'{name}-')), None)
            if bundled is not None:
                found = OUT / Path(bundled).name
                found.write_bytes(archive.read(bundled))
    if found is None:
        raise FileNotFoundError(f'Missing {group}:{name}:{version} in Gradle cache or {sr}')
    combined_paths.append(str(found))
combined_cp = os.pathsep.join([cp, *combined_paths])


def run(argv, name):
    with (OUT / (name + '.log')).open('w', encoding='utf-8') as log:
        result = subprocess.run([str(x) for x in argv], cwd=OUT, stdout=log, stderr=subprocess.STDOUT)
    if result.returncode:
        print((OUT / (name + '.log')).read_text(encoding='utf-8', errors='replace'))
        raise SystemExit(result.returncode)
    print('PASS ' + name, flush=True)


run([JAVA / 'javac.exe', '-encoding', 'UTF-8', '-proc:none', '-cp', cp, '-d', OUT,
     ROOT / 'tools/render-checks/RunRegression.java',
     ROOT / 'tools/render-checks/ShadowMixinCheck.java', ROOT / 'tools/render-checks/RemapDependency.java',
     ROOT / 'tools/render-checks/SrIntegrationCheck.java'], 'compile')
for mode in ['default', 'missing-sr', 'missing-iris', 'incompatible', 'bad-dispatch-constructor',
             'bad-constants-constructor', 'duplicate', 'migration', 'named']:
    classpath = os.pathsep.join([str(OUT), *paths]) if mode == 'missing-sr' else cp
    if mode == 'missing-iris':
        classpath = os.pathsep.join([str(OUT), *[p for p in paths if not Path(p).name.startswith('oculus-')], str(sr)])
    run([JAVA / 'java.exe', '-cp', classpath, 'SrIntegrationCheck', mode], mode)
run([JAVA / 'java.exe', '-cp', combined_cp, 'SrIntegrationCheck', 'combined'], 'combined')

reverse = []
for line in (BUILD / 'moddev/artifacts/intermediateToNamed.srg').read_text().splitlines():
    parts = line.split()
    if parts[0] == 'MD:':
        reverse.append('MD: ' + ' '.join([parts[3], parts[4], parts[1], parts[2]]))
    elif parts[0] == 'FD:':
        reverse.append('FD: ' + ' '.join([parts[2], parts[1]]))
(OUT / 'named-to-srg.srg').write_text('\n'.join(reverse) + '\n')
forge = BUILD / 'moddev/artifacts/forge-1.20.1-47.4.20.jar'
run([JAVA / 'java.exe', '-cp', cp, 'RemapDependency', OUT / 'named-to-srg.srg', forge, OUT / 'forge-srg.jar'], 'remap-forge')
version = next(line.split('=', 1)[1].strip() for line in (ROOT / 'gradle.properties').read_text().splitlines() if line.startswith('mod_version'))
platform = os.environ.get('NATIVE_PLATFORM', 'windows')
release = next((p for p in [
    BUILD / f'libs/noxy-{version}+1.20.1-legacyforge-{platform}.jar',
    BUILD / f'libs/noxy-{version}+1.20.1-legacyforge.jar',
    *sorted(p for p in (BUILD / 'libs').glob(f'noxy-{version}+1.20.1-legacyforge-*.jar') if not p.name.endswith('-sources.jar')),
] if p.is_file()), BUILD / f'libs/noxy-{version}+1.20.1-legacyforge-{platform}.jar')
if not release.is_file():
    raise FileNotFoundError(f'Missing built Noxy JAR: {release} (run :1.20.1-forge:build first)')
production = [str(OUT), str(release), str(OUT / 'forge-srg.jar')]
for raw in paths:
    path = Path(raw)
    if path in [BUILD / 'classes/java/main', BUILD / 'resources/main', forge]:
        continue
    for mod, ver in [('oculus', '1.20.1-1.8.0'), ('embeddium', '0.3.31+mc1.20.1')]:
        if path.name.startswith(mod + '-'):
            found = next((cache / 'maven.modrinth' / mod / ver).rglob(f'{mod}-{ver}.jar'), None)
            if found is None and mod == 'oculus':
                local_mod = ROOT / 'build/rebuild-check/client/mods' / f'{mod}-{ver}.jar'
                if local_mod.is_file():
                    found = local_mod
            if found is None:
                raise FileNotFoundError(f'Missing {mod}-{ver}.jar in Gradle cache')
            raw = str(found)
    production.append(raw)
production.append(str(sr))
run([JAVA / 'java.exe', '-cp', os.pathsep.join(production), 'SrIntegrationCheck', 'srg'], 'srg')

photon = Path(os.environ.get('PHOTON_ROOT', ROOT.parent.parent / 'mc-shaders/photon'))
run([JAVA / 'javac.exe', '-encoding', 'UTF-8', '-proc:none', '-cp', cp, '-d', OUT,
     ROOT / 'tools/render-checks/SrPhotonDepthCheck.java',
     *[photon / 'tests' / (name + '.java') for name in ['SuperResolutionCheck', 'LodShadowPositionCheck', 'SrColorHistoryCheck']]], 'compile-photon')
run([JAVA / 'java.exe', '-cp', cp, 'SrPhotonDepthCheck', photon], 'photon-depth')
