"""Build a single-source Mihon repository from a verified release APK."""
import json
import os
from pathlib import Path
import re
import subprocess
from zipfile import ZipFile

root = Path(__file__).resolve().parents[1]
build = root / "src/zh/wenku8/build"
tools = Path(os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT") or Path.home() / "Android/Sdk") / "build-tools/37.0.0"
pkg = "eu.kanade.tachiyomi.extension.zh.wenku8"
fingerprint = "42d17314967864dfe2e7ee44a5431019d168c2e44d085a85a2e909dbd6748ebb"
info = json.loads((build / "keiyoushi-source-info.json").read_text())
version, code = info["versionName"], info["versionCode"]
apk = build / f"outputs/apk/release/tachiyomi-zh.wenku8-v{version}.apk"
source, = info["sources"]
if info["packageName"] != pkg or source["id"] != 845240625336071213 or not version.startswith("1.6."):
    raise SystemExit("Unexpected source or version")
cert = subprocess.check_output([tools / "apksigner", "verify", "--print-certs", apk], text=True)
if "certificate SHA-256 digest: " + fingerprint not in cert:
    raise SystemExit("Unexpected signing certificate")
badging = subprocess.check_output([tools / "aapt2", "dump", "badging", apk], text=True)
if not badging.startswith(f"package: name='{pkg}' versionCode='{code}' versionName='{version}' ") or "name='tachiyomi.extension'" not in badging:
    raise SystemExit("APK metadata mismatch")
with ZipFile(apk) as z:
    icon = z.read(re.search(r"application-icon-640:'([^']+)'", badging)[1])
    dex = z.read("classes.dex")
    if b"bilinovel" in dex.lower() or "勾选云书架后".encode() in dex:
        raise SystemExit("Unexpected content in APK")
meta = dict(name="轻小说文库", shortName="文库", website="https://github.com/Clmbrp/wenku8-extension",
            signingKeyFingerprint=fingerprint)
index = [dict(name="Tachiyomi: " + info["name"], pkg=pkg, apk=apk.name, lang="zh", code=code,
              version=version, nsfw=int(info["contentWarning"] != 0), sources=[dict(source, id=str(source["id"]))])]

def encode(data):
    return json.dumps(data, ensure_ascii=False, separators=(",", ":")).encode()

files = {"repo.json": encode(dict(meta=meta)), "index.min.json": encode(index),
         f"apk/{apk.name}": apk.read_bytes(), f"icon/{pkg}.png": icon,
         "LICENSE": (root / "LICENSE").read_bytes(), "NOTICE": (root / "NOTICE").read_bytes()}
out = root / "build" / f"distribution-{version}"
with ZipFile(out.parent / f"wenku8-v{version}.zip", "w") as archive:
    for name, content in files.items():
        target = out / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(content)
        archive.writestr(name, content)
print(out)
