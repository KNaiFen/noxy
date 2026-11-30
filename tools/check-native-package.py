"""Check platform isolation and optionally load natives from an installation JAR."""
import argparse
from io import BytesIO
import os
from pathlib import Path
import subprocess
import tempfile
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('jar', type=Path)
parser.add_argument('--platform', choices=['windows', 'linux', 'macos-arm64'], required=True)
parser.add_argument('--kind', choices=['noxy', 'vd'], required=True)
parser.add_argument('--java', default='java')
parser.add_argument('--javac', default='javac')
parser.add_argument('--lwjgl', type=Path, help='Minecraft LWJGL core JAR for Noxy native execution')
parser.add_argument('--lwjgl-native', type=Path, help='Matching Minecraft LWJGL core native JAR')
parser.add_argument('--verify-only', action='store_true', help='Check contents without executing target-platform code')
options = parser.parse_args()
options.jar = options.jar.resolve()
platform = options.platform
expected = {
    'windows': {'librocksdbjni-win64.dll', 'net/jpountz/util/win32/amd64/liblz4-java.so',
                'windows/x64/org/lwjgl/zstd/lwjgl_zstd.dll', 'win/amd64/libzstd-jni-1.5.7-6.dll'},
    'linux': {'librocksdbjni-linux64.so', 'librocksdbjni-linux64-musl.so', 'net/jpountz/util/linux/amd64/liblz4-java.so',
              'linux/x64/org/lwjgl/zstd/liblwjgl_zstd.so', 'linux/amd64/libzstd-jni-1.5.7-6.so'},
    'macos-arm64': {'librocksdbjni-osx-arm64.jnilib', 'net/jpountz/util/darwin/aarch64/liblz4-java.dylib',
                    'macos/arm64/org/lwjgl/zstd/liblwjgl_zstd.dylib', 'darwin/aarch64/libzstd-jni-1.5.7-6.dylib'}
}[platform]
expected = {name for name in expected if ('jpountz' in name or 'lwjgl' in name) == (options.kind == 'noxy') or 'rocksdbjni' in name}
out = ROOT / 'build/native-checks'
out.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(prefix='package-', dir=out) as temp:
    directory = Path(temp)
    natives = set()
    classpath = [options.jar]

    def inspect(archive):
        for name in archive.namelist():
            assert not any(token in name for token in ['/storage/lmdb/', '/storage/redis/', '/storage/inmemory/',
                                                       'DHImporter', 'sqlite', 'jedis', 'lwjgl-lmdb', 'commons-pool', '/xz-']), name
            if name.endswith(('.dll', '.so', '.dylib', '.jnilib')):
                natives.add(name)
            if name.endswith('.jar'):
                target = directory / Path(name).name
                target.write_bytes(archive.read(name))
                classpath.append(target)
                with ZipFile(BytesIO(target.read_bytes())) as nested:
                    inspect(nested)

    with ZipFile(options.jar) as archive:
        neoforge = options.kind == 'noxy' and 'META-INF/neoforge.mods.toml' in archive.namelist()
        if neoforge:
            expected = {name for name in expected if 'jpountz' not in name}
        inspect(archive)
    assert natives == expected, (options.jar.name, natives, expected)
    print('PACKAGE_CONTENT_PASS', options.jar.name, options.jar.stat().st_size, sorted(natives), flush=True)
    if not options.verify_only:
        if options.kind == 'noxy':
            if not options.lwjgl or not options.lwjgl_native:
                parser.error('Noxy native execution needs --lwjgl and --lwjgl-native')
            classpath += [options.lwjgl.resolve(), options.lwjgl_native.resolve()]
        cp = os.pathsep.join(str(p) for p in classpath)
        subprocess.run([options.javac, '-proc:none', '--release', '17', '-cp', cp, '-d', str(directory),
                        str(ROOT / 'tools/native-checks/NativeLibraryCheck.java')], check=True)
        subprocess.run([options.java, '-cp', str(directory) + os.pathsep + cp,
                        'NativeLibraryCheck', str(directory), 'noxy-neoforge' if neoforge else options.kind], cwd=directory, check=True)
