"""仅复用输入一致且校验通过的后端验证结果。"""
import hashlib
import os
from pathlib import Path
import shutil
import sys
import urllib.request

cache = Path(".verified")
target = Path("backend/applications/server/target")
jar = "server-0.1.0-SNAPSHOT.jar"
files = [jar, "openapi.json"]


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def fingerprint():
    h = hashlib.sha256()
    for root in ("backend", "contracts", "tools/migration", "deploy", ".gitlab-ci.yml"):
        base = Path(root)
        for p in sorted(base.rglob("*")) if base.is_dir() else [base]:
            if p.is_file() and "target" not in p.parts and ".m2" not in p.parts:
                h.update(f"{p}:{digest(p)}\n".encode())
    return h.hexdigest()


def manifest(folder):
    return "\n".join([fingerprint()] + [digest(folder / f) for f in files])


if sys.argv[1] == "restore":
    try:
        if (cache / "manifest").read_text() != manifest(cache):
            sys.exit(1)
    except OSError:
        sys.exit(1)
    target.mkdir(parents=True, exist_ok=True)
    for name in files:
        shutil.copyfile(cache / name, target / name)
    print("复用已验证的 JAR 和 OpenAPI")
elif sys.argv[1] == "save":
    cache.mkdir(exist_ok=True)
    for name in files:
        shutil.copyfile(target / name, cache / name)
    (cache / "manifest").write_text(manifest(cache))
elif sys.argv[1] == "publish":
    # GitLab 普通 artifacts 上限 100 MB，JAR 单独通过项目包仓库传递。
    env = os.environ
    sha = digest(target / jar)
    url = (f"{env['TS_PACKAGE_API']}/projects/{env['CI_PROJECT_ID']}"
           f"/packages/generic/verified-server/{env['CI_JOB_ID']}/server.jar")
    with (target / jar).open("rb") as stream:
        headers = {"JOB-TOKEN": env["CI_JOB_TOKEN"], "Content-Length": str(os.fstat(stream.fileno()).st_size),
                   "Content-Type": "application/octet-stream"}
        with urllib.request.urlopen(urllib.request.Request(url, stream, headers, method="PUT"), timeout=300) as response:
            if response.status != 201:
                raise RuntimeError(response.status)
    Path("server.env").write_text(f"SERVER_JOB={env['CI_JOB_ID']}\nSERVER_SHA={sha}\n")
else:
    sys.exit("未知操作")
