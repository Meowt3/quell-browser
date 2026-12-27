"""Complete the manual GeckoView dependency set with the pinned WebAuthn runtime."""
import hashlib
from pathlib import Path
import shutil
import subprocess
import tempfile
import zipfile

root = Path(__file__).resolve().parent
cache = root / 'deps/cache'
extracted = root / 'deps/extracted'
cache.mkdir(parents=True, exist_ok=True)
extracted.mkdir(parents=True, exist_ok=True)
for line in (root / 'fido.lock').read_text().splitlines():
    group, artifact, version, digest = line.split()
    archive = cache / f'{group}_{artifact}_{version}.aar'
    if not archive.exists():
        url = ('https://dl.google.com/dl/android/maven2/' + group.replace('.', '/') +
               f'/{artifact}/{version}/{artifact}-{version}.aar')
        with tempfile.NamedTemporaryFile(dir=cache, delete=False) as tmp:
            try:
                subprocess.run(['curl', '--fail', '--silent', '--show-error', '--retry', '2',
                                '--max-time', '90', url], stdout=tmp, check=True)
                if hashlib.sha256(Path(tmp.name).read_bytes()).hexdigest() != digest:
                    raise SystemExit(f'Invalid download: {artifact}')
                Path(tmp.name).replace(archive)
            finally:
                Path(tmp.name).unlink(missing_ok=True)
    if hashlib.sha256(archive.read_bytes()).hexdigest() != digest:
        raise SystemExit(f'Invalid cache entry: {archive}')
    dest = extracted / f'{group}_{artifact}'
    with tempfile.TemporaryDirectory(dir=extracted) as temp, zipfile.ZipFile(archive) as aar:
        staging = Path(temp) / 'aar'
        aar.extractall(staging)
        if dest.exists():
            shutil.rmtree(dest)
        staging.rename(dest)
