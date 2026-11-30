"""Resolve the same nested mod libraries that NeoForge's JarJar adds at launch."""
from pathlib import Path
from zipfile import ZipFile
import os


def runtime_paths(build, out, neoforge):
    paths = (build / 'render-check-classpath.txt').read_text().strip().split(os.pathsep)
    if not neoforge:
        cache = Path.home() / '.gradle/caches/modules-2/files-2.1/org.lwjgl'
        paths += [str(p) for p in cache.glob('*/3.3.1/*/*-natives-windows.jar')]
        return paths

    for path in map(Path, paths[:]):
        if not path.name.startswith(('neoforge-', 'sodium-', 'iris-')) or path.suffix != '.jar':
            continue
        with ZipFile(path) as jar:
            for entry in jar.namelist():
                name = Path(entry).name
                if not entry.startswith('META-INF/jarjar/') or not name.endswith('.jar'):
                    continue
                if name.startswith('net.neoforged.neoforge-coremods-'):
                    continue
                target = out / name
                target.write_bytes(jar.read(entry))
                paths.append(str(target))
    return paths
