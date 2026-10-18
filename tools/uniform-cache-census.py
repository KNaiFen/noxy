"""Read an offline client storage directly; verify every database file stays byte-identical.

Uses the existing render-check classpath and never opens the production writable backend.
Choose --compression from the save's config.json (CompressionAdaptor/ZSTD => zstd).
Only use a stopped cache. This census does not measure active sections or the array pool.
"""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[1]


def fingerprint(directory):
    files = {}
    for path in sorted(directory.rglob('*')):
        if path.is_file():
            with path.open('rb') as stream:
                files[str(path.relative_to(directory))] = (path.stat().st_size, hashlib.file_digest(stream, 'sha256').hexdigest())
    return files


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('storage', type=Path, nargs='+')
    parser.add_argument('--compression', choices=('zstd', 'none'), required=True)
    parser.add_argument('--replay', action='store_true', help='Baseline actual SaveLoad/WorldSection pipeline on first 2048 sorted keys, one warmup + five rounds at 0/1/10/100%% writes')
    parser.add_argument('--replay-spaced', action='store_true', help='Same baseline using 2048 equally spaced full-index keys; preserves the prefix result as a separate method')
    args = parser.parse_args()
    output = ROOT / 'build/cache-census'
    output.mkdir(parents=True, exist_ok=True)
    java = Path(os.environ.get('JAVA_HOME', 'C:/Program Files/Java/jdk-21')) / 'bin'
    classpath = (ROOT / 'versions/1.20.1-forge/build/render-check-classpath.txt').read_text()
    subprocess.run([str(java / 'javac.exe'), '-proc:none', '-cp', classpath, '-d', str(output),
                    str(ROOT / 'tools/cache-census/UniformCacheCensus.java')], check=True)
    for storage in args.storage:
        storage = storage.resolve(strict=True)
        before = fingerprint(storage)
        result = subprocess.run([str(java / 'java.exe'), '-cp', str(output) + os.pathsep + classpath,
                                 'UniformCacheCensus', str(storage), args.compression, *(['replay-spaced'] if args.replay_spaced else ['replay'] if args.replay else [])], capture_output=True, text=True)
        after = fingerprint(storage)
        if before != after:
            raise RuntimeError(f'Cache changed while reading; discard census: {storage}')
        if result.returncode:
            raise RuntimeError(result.stderr)
        manifest = hashlib.sha256(repr(before).encode()).hexdigest()
        print(f'storage={storage}\nfiles={len(before)} bytes={sum(v[0] for v in before.values())} sha256_manifest={manifest}')
        print(result.stdout, end='')
        print('database_files_unchanged=true active_sections=unknown array_pool=unknown', flush=True)


if __name__ == '__main__':
    main()
