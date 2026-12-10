"""Offline native render regressions. Uses a hidden OpenGL context, never a game world."""
from pathlib import Path
import argparse
import os
import subprocess

from render_check_classpath import runtime_paths

ROOT = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--variant', choices=('1.20.1-forge', '1.21.1-neoforge'), default='1.20.1-forge')
parser.add_argument('checks', nargs='*')
args = parser.parse_args()
neoforge = args.variant == '1.21.1-neoforge'
BUILD = ROOT / 'versions' / args.variant / 'build'
OUT = ROOT / 'build/render-checks'
if neoforge:
    OUT = OUT / args.variant
OUT.mkdir(parents=True, exist_ok=True)
JAVA = Path(os.environ.get('JAVA_HOME', 'C:/Program Files/Java/jdk-21')) / 'bin'
paths = runtime_paths(BUILD, OUT, neoforge)
cp = os.pathsep.join([str(OUT), *dict.fromkeys(paths)])
checks = args.checks or ['StorageBackendCheck', 'NoxyConfigCheck', 'SettingsCheck', 'ServiceBudgetCheck', 'SectionPoolAndSaveLimitCheck', 'ModelSwitchCheck', 'BiomeCheck', 'BiomeUploadBatchCheck', 'TraversalCheck', 'TranslucentCheck', 'SceneUniformCheck', 'HiZCheck', 'MeshWaitCheck', 'ModelUploadCheck',
                         'ShadowContractCheck', 'ShadowTraversalCheck', 'ShadowLifecycleCheck', 'ShadowCommandCheck',
                         'EmptyMeshRaceCheck', 'NeighborMeshRaceCheck', 'LodSeamCheck', 'MeshPassCheck', 'LayeredMeshCheck', 'SeasonalSnowCheck', 'SeasonRefreshCheck', 'MeshSingleFlightCheck', 'OccupancyBatchCheck', 'UnchangedSnapshotCheck', 'CoveredSaveCheck', 'SnapshotConversionCheck', 'ChunkBoundsReloadCheck', 'ObjectDepthCheck', 'SamplerLifecycleCheck', 'GlStateRestoreCheck', 'SablePlotGuardCheck', 'SableDepthOcclusionCheck', 'UploadStreamCheck', 'AsyncUploadCheck', 'CoverageCheckpointCheck', 'RenderInitFailureCheck', 'CompatHardeningCheck']
if neoforge and not args.checks:
    checks = ['NeoForgeSettingsCheck' if name == 'SettingsCheck' else name for name in checks]
client_extra, = (Path(p) for p in paths if 'client-extra' in Path(p).name)
photon = Path(os.environ.get('PHOTON_ROOT', ROOT.parent.parent / 'mc-shaders/photon')).resolve()
launch = [JAVA / 'java.exe', f'-Dnoxy.check.project={ROOT}', *(['-Dnoxy.check.neoforge=true'] if neoforge else []), '-cp', cp, 'RunRegression']

def run(args, name):
    with (OUT / (name + '.log')).open('w', encoding='utf-8') as log:
        result = subprocess.run([str(x) for x in args], cwd=OUT, stdout=log, stderr=subprocess.STDOUT,
                                env={**os.environ, 'PHOTON_ROOT': str(photon)})
    if result.returncode:
        print((OUT / (name + '.log')).read_text(encoding='utf-8', errors='replace'))
        raise SystemExit(result.returncode)
    print('PASS ' + name, flush=True)
    if name == 'CompatHardeningCheck' or name.startswith('RenderInitFailureCheck'):
        for line in (OUT / (name + '.log')).read_text(encoding='utf-8', errors='replace').splitlines():
            if '_PASS ' in line:
                print(line, flush=True)

section_fixture = [ROOT / 'tools/render-checks' / args.variant / 'SodiumSection.java'] if 'ChunkBoundsReloadCheck' in checks else []
sable_fixture = [ROOT / 'tools/render-checks/sable/SubLevelContainer.java'] if {'SablePlotGuardCheck', 'SableDepthOcclusionCheck', 'CompatHardeningCheck'}.intersection(checks) else []
depth_fixture = ['ObjectDepthCheck'] if 'HistoryBugPropertyCheck' in checks and 'ObjectDepthCheck' not in checks else []
run([JAVA / 'javac.exe', '-encoding', 'UTF-8', '-proc:none', '-cp', cp, '-d', OUT,
     ROOT / 'tools/render-checks/RunRegression.java',
     *section_fixture, *sable_fixture,
     *[ROOT / 'tools/render-checks' / (name + '.java') for name in checks + depth_fixture]], 'compile')
for name in checks:
    if name in ('ShadowReceiverCheck', 'ShadowCompareCheck'):
        run([*launch, name, photon / 'shaders/include/lighting/shadows/lod.glsl'], name)
    elif name == 'BlockShapeCheck':
        run([*launch, name, client_extra], name)
    elif name == 'ModelSwitchCheck':
        for layers, depth in [('false','false'), ('true','false'), ('true','true')]:
            run([*launch, name, client_extra, layers, depth], name+'-'+layers+'-'+depth)
    elif name == 'SectionPoolAndSaveLimitCheck':
        for heap, pool, ingest in [('2G', '64', '512'), ('4G', '128', '800'), ('7G', '256', '1200')]:
            run([launch[0], f'-Xmx{heap}', *launch[1:], name, pool, ingest], name + '-' + heap)
    elif name == 'SablePlotGuardCheck':
        for mode in ('absent', 'no-platform', 'present'):
            run([*launch, name, mode], name+'-'+mode)
    elif name == 'CompatHardeningCheck':
        version = next(line.split('=', 1)[1].strip() for line in (ROOT / 'gradle.properties').read_text().splitlines() if line.startswith('mod_version'))
        artifact = args.variant if neoforge else '1.20.1-legacyforge'
        release = BUILD / 'libs' / f'noxy-{version}+{artifact}-{os.getenv("NATIVE_PLATFORM", "windows")}.jar'
        run([*launch, name, release], name)
    elif name == 'RenderInitFailureCheck':
        tracked = [launch[0], '-Dorg.lwjgl.util.DebugAllocator=true', *launch[1:]]
        for mode in ('normal', 'iris-fallback'):
            run([*tracked, name, mode], name + '-' + mode)
    else:
        run([*launch, name, BUILD / 'classes/java/main'], name)
