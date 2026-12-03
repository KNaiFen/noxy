"""Transform the built Noxy JAR against real NeoForge, Sodium, Iris, Chunky and SR classes."""
from pathlib import Path
from zipfile import ZipFile
from hashlib import file_digest
import json
import os
import subprocess
import tomllib

from render_check_classpath import runtime_paths

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / 'versions/1.21.1-neoforge/build'
OUT = ROOT / 'build/neoforge-mixins'
OUT.mkdir(parents=True, exist_ok=True)
JAVA = Path(os.environ.get('JAVA_HOME', 'C:/Program Files/Java/jdk-21')) / 'bin'
SR = Path(os.environ.get('SR_JAR', ROOT.parent / '.upstream/superresolution-api/superresolution-1.21.1-neoforge.jar'))
version = next(line.split('=', 1)[1].strip() for line in (ROOT / 'gradle.properties').read_text().splitlines() if line.startswith('mod_version'))
release = BUILD / 'libs' / f'noxy-{version}+1.21.1-neoforge-{os.getenv("NATIVE_PLATFORM", "windows")}.jar'
with release.open('rb') as binary:
    print(f'{release} SHA-256={file_digest(binary, "sha256").hexdigest()}', flush=True)
paths = [str(release), *[p for p in runtime_paths(BUILD, OUT, True)
                        if Path(p) not in (BUILD / 'classes/java/main', BUILD / 'resources/main')]]
with ZipFile(release) as jar:
    meta = tomllib.loads(jar.read('META-INF/neoforge.mods.toml').decode())
    configs = [item['config'] for item in meta['mixins']]
    for config in configs:
        data = json.loads(jar.read(config))
        assert data['required'] and data['injectors']['defaultRequire'] == 1


def run(args, name):
    with (OUT / (name + '.log')).open('w', encoding='utf-8') as log:
        status = subprocess.run([str(x) for x in args], cwd=OUT, stdout=log, stderr=subprocess.STDOUT).returncode
    output = (OUT / (name + '.log')).read_text(encoding='utf-8', errors='replace')
    if status:
        print(output)
        raise SystemExit(status)
    print('PASS ' + name, flush=True)
    for line in output.splitlines():
        if '_PASS ' in line:
            print(line, flush=True)


def cp(entries):
    return os.pathsep.join(dict.fromkeys([str(OUT), *map(str, entries)]))


def java(main, entries, *args):
    return [JAVA / 'java.exe', '-Dnoxy.check.neoforge=true', '-cp', cp(entries), main, *args]


run([JAVA / 'javac.exe', '-encoding', 'UTF-8', '-proc:none', '-cp', cp([*paths, SR]), '-d', OUT,
     *[ROOT / 'tools/render-checks' / (name + '.java') for name in
       ('RunRegression', 'ShadowMixinCheck', 'SrIntegrationCheck', 'NeoForgeMixinCheck')]], 'compile')
run(java('NeoForgeMixinCheck', [*paths, SR], 'standard', *configs), 'all-mixins')
run(java('NeoForgeMixinCheck', [*paths, SR], 'valkyrienskies', *configs), 'valkyrienskies-mixins')
run(java('NeoForgeMixinCheck', [*[p for p in paths if not Path(p).name.lower().startswith('chunky')], SR],
         'missing-chunky', *configs), 'missing-chunky-mixins')
for mode in ('default', 'missing-sr', 'missing-iris', 'incompatible', 'bad-dispatch-constructor',
             'bad-constants-constructor', 'duplicate', 'named'):
    entries = paths if mode == 'missing-sr' else [*paths, SR]
    if mode == 'missing-iris':
        entries = [p for p in entries if not Path(p).name.startswith('iris-')]
    run(java('SrIntegrationCheck', entries, mode), 'sr-' + mode)
