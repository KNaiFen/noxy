"""Offline native render regressions. Uses a hidden OpenGL context, never a game world."""
from pathlib import Path
import os
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / 'versions/1.20.1-forge/build'
OUT = ROOT / 'build/render-checks'
OUT.mkdir(parents=True, exist_ok=True)
JAVA = Path(os.environ.get('JAVA_HOME', 'C:/Program Files/Java/jdk-21')) / 'bin'
paths = (BUILD / 'render-check-classpath.txt').read_text().split(os.pathsep)
cache = Path.home() / '.gradle/caches/modules-2/files-2.1'
paths += [str(p) for p in (cache / 'org.lwjgl').glob('*/*/*/*-natives-windows.jar') if '3.3.1' in str(p)]
cp = os.pathsep.join([str(OUT), *dict.fromkeys(paths)])
checks = sys.argv[1:] or ['StorageBackendCheck', 'NoxyConfigCheck', 'SettingsCheck', 'ServiceBudgetCheck', 'ModelSwitchCheck', 'BiomeCheck', 'BiomeUploadBatchCheck', 'TraversalCheck', 'TranslucentCheck', 'SceneUniformCheck', 'HiZCheck', 'MeshWaitCheck', 'ModelUploadCheck',
                         'ShadowContractCheck', 'ShadowTraversalCheck', 'ShadowLifecycleCheck', 'ShadowCommandCheck',
                         'EmptyMeshRaceCheck', 'NeighborMeshRaceCheck', 'LodSeamCheck', 'MeshPassCheck', 'LayeredMeshCheck', 'SeasonalSnowCheck', 'SeasonRefreshCheck', 'MeshSingleFlightCheck', 'OccupancyBatchCheck', 'UnchangedSnapshotCheck', 'CoveredSaveCheck', 'SnapshotConversionCheck', 'ChunkBoundsReloadCheck', 'ObjectDepthCheck', 'SamplerLifecycleCheck', 'UploadStreamCheck', 'AsyncUploadCheck', 'CoverageCheckpointCheck']

def run(args, name):
    with (OUT / (name + '.log')).open('w', encoding='utf-8') as log:
        result = subprocess.run([str(x) for x in args], cwd=OUT, stdout=log, stderr=subprocess.STDOUT)
    if result.returncode:
        print((OUT / (name + '.log')).read_text(encoding='utf-8', errors='replace'))
        raise SystemExit(result.returncode)
    print('PASS ' + name, flush=True)

run([JAVA / 'javac.exe', '-proc:none', '-cp', cp, '-d', OUT,
     ROOT / 'tools/render-checks/RunRegression.java',
     *[ROOT / 'tools/render-checks' / (name + '.java') for name in checks]], 'compile')
for name in checks:
    if name in ('ShadowReceiverCheck', 'ShadowCompareCheck'):
        photon = Path(os.environ['PHOTON_ROOT'])
        run([JAVA / 'java.exe', '-cp', cp, 'RunRegression', name,
             photon / 'shaders/include/lighting/shadows/lod.glsl'], name)
    elif name == 'BlockShapeCheck':
        run([JAVA / 'java.exe', '-cp', cp, 'RunRegression', name,
             BUILD / 'moddev/artifacts/client-extra-1.20.1-47.4.20.jar'], name)
    elif name == 'ModelSwitchCheck':
        for layers, depth in [('false','false'), ('true','false'), ('true','true')]:
            run([JAVA / 'java.exe', '-cp', cp, 'RunRegression', name,
                 BUILD / 'moddev/artifacts/client-extra-1.20.1-47.4.20.jar', layers, depth], name+'-'+layers+'-'+depth)
    else:
        run([JAVA / 'java.exe', '-cp', cp, 'RunRegression', name, BUILD / 'classes/java/main'], name)
