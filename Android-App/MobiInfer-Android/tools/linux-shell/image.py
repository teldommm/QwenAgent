"""Generate an indexed offline image. Docker only runs on the build host."""
import base64, hashlib, io, os, shutil, subprocess, tarfile, tempfile, urllib.request
from pathlib import Path
from prepare import valid_path, write_index, source_manifest

VERSION = "0.35.0"
URL = f"https://registry.npmjs.org/@qwen-code/qwen-code/-/qwen-code-{VERSION}.tgz"
SHA512 = "KJPGz1pkgW5oM9O63LhoRGdRQtNxJR04hnJP3NZKzP083iJals0P+m3sjVleTAa7DLE4kCCqLDbcV9cMjaUgkA=="
HERE = Path(__file__).parent

def normalize(src, dest):
    # Docker's tar can contain hard links, absolute symlinks and omitted parents.
    with tarfile.open(src) as inp, tarfile.open(dest, "w:gz", compresslevel=5) as out:
        seen = set()
        for item in inp:
            name = item.name.removeprefix("./").rstrip("/")
            if name in ("", "."): continue
            valid_path(name)
            if name in ("etc/hosts", "etc/resolv.conf", "etc/hostname"): continue
            if name.startswith(("dev/", "proc/", "sys/")): continue
            if name in seen:
                if item.isdir(): continue
                raise ValueError(name)
            for parent in reversed(Path(name).parents):
                if str(parent) == "." or str(parent) in seen: continue
                d = tarfile.TarInfo(str(parent))
                d.type, d.mode = tarfile.DIRTYPE, 0o755
                out.addfile(d)
                seen.add(str(parent))
            seen.add(name)
            info = tarfile.TarInfo("./"+name)
            info.mode = item.mode & 0o777
            if item.isdir() or item.issym():
                info.type, info.linkname = item.type, item.linkname
                out.addfile(info)
            elif item.isfile() or item.islnk():
                with inp.extractfile(item) as f:
                    info.size = f.seek(0,2)
                    f.seek(0)
                    out.addfile(info, f)
            else: raise ValueError(name)
        for name, value in [('etc/hosts', b'127.0.0.1 localhost\n'), ('etc/resolv.conf', b'')]:
            info = tarfile.TarInfo('./'+name)
            info.size = len(value)
            out.addfile(info, io.BytesIO(value))

def build(alpine, assets, cache, offline):
    inputs = [alpine, HERE/'Agent.Dockerfile', HERE/'bridge.mjs', Path(__file__)]
    key = hashlib.sha256(b''.join(p.read_bytes() for p in inputs)).hexdigest()
    cached = cache / ('agent-'+key+'.bin')
    marker = cached.with_suffix('.sha256')
    def digest(p):
        h = hashlib.sha256()
        with p.open('rb') as f:
            for data in iter(lambda: f.read(1048576), b''): h.update(data)
        return h.hexdigest()
    if not (cached.exists() and marker.exists() and digest(cached)==marker.read_text()):
        if offline: raise RuntimeError('Prepare the agent image once with an online Gradle build')
        with tempfile.TemporaryDirectory(dir=cache) as tmp:
            work = Path(tmp)
            ctx = work/'context'
            ctx.mkdir()
            shutil.copyfile(alpine, ctx/'alpine.tar.gz')
            shutil.copyfile(HERE/'bridge.mjs', ctx/'bridge.mjs')
            shutil.copyfile(HERE/'Agent.Dockerfile', ctx/'Dockerfile')
            with urllib.request.urlopen(URL, timeout=180) as response:
                payload = response.read()
            if hashlib.sha512(payload).digest()!=base64.b64decode(SHA512):
                raise ValueError('Qwen Code archive integrity mismatch')
            (ctx/'qwen.tgz').write_bytes(payload)
            subprocess.run(['docker','buildx','build','--platform','linux/arm64',
                '--output','type=tar,dest='+str(work/'root.tar'),str(ctx)],check=True)
            normalize(work/'root.tar',work/'image.bin')
            os.replace(work/'image.bin',cached)
            marker.write_text(digest(cached))
    dest = assets/'image.bin'
    shutil.copyfile(cached,dest)
    write_index(dest,assets/'image.tsv')
    sha = digest(dest)
    (assets/'image.properties').write_text(f'version=alpine-agent-{sha[:20]}\nsha256={sha}\n')
    (assets/'sources.txt').write_text(source_manifest(dest)+f'\nQwen Code {VERSION} Apache-2.0 {URL} sha512-{SHA512}\n',encoding='utf8')
