"""Keep one private local Android signing identity across upgrades."""
from __future__ import annotations

from argparse import ArgumentParser
import base64
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import secrets
import subprocess
from tempfile import TemporaryDirectory

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import pkcs12
from cryptography.x509.oid import NameOID

from backend.phone_sync import atomic_secret


ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / "android"
TOOLS = ANDROID / ".tools"
IDENTITY = ROOT / "data" / "phone-apk-signing" / "identity.json"
UNSIGNED = ANDROID / "app" / "build" / "outputs" / "apk" / "release" / "app-release-unsigned.apk"
DESTINATION = ROOT / "releases" / "fortune-light-android.apk"


def local_identity():
    if IDENTITY.is_file():
        return json.loads(IDENTITY.read_text(encoding="utf-8"))
    IDENTITY.parent.mkdir(parents=True, exist_ok=True)
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "Fortune Light local Android")])
    now = datetime.now(timezone.utc)
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .public_key(key.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(days=1)).not_valid_after(now + timedelta(days=365 * 30))
            .sign(key, hashes.SHA256()))
    password = secrets.token_urlsafe(32)
    encoded = pkcs12.serialize_key_and_certificates(b"fortune-light", key, cert, None,
                                                     serialization.BestAvailableEncryption(password.encode()))
    recorded = {"store": base64.b64encode(encoded).decode(), "password": password}
    with TemporaryDirectory(dir=IDENTITY.parent, prefix="new-identity-") as directory:
        staged = Path(directory) / IDENTITY.name
        atomic_secret(staged, json.dumps(recorded).encode("utf-8"))
        try:
            if os.name == "nt":
                staged.rename(IDENTITY)
            else:
                os.link(staged, IDENTITY)
        except FileExistsError:
            return json.loads(IDENTITY.read_text(encoding="utf-8"))
    return recorded


def main():
    parser = ArgumentParser(description="为本机安装签署安卓采集端")
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--arm64", action="store_true")
    args = parser.parse_args()
    destination = DESTINATION.with_name("fortune-light-android-arm64.apk") if args.arm64 else DESTINATION
    java = args.java_home.resolve() / "bin" / ("java.exe" if os.name == "nt" else "java")
    signer = TOOLS / "sdk" / "build-tools" / "35.0.0" / "lib" / "apksigner.jar"
    if not all(path.is_file() for path in (java, signer, UNSIGNED)):
        parser.error("需要可用的 Java、Android Build Tools 35.0.0 及 :app:assembleRelease 产物")

    import zipfile
    with zipfile.ZipFile(UNSIGNED) as apk:
        expected = {"arm64-v8a"} if args.arm64 else {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}
        for library in ("libiroh_ffi.so", "libjnidispatch.so"):
            if {name.split("/")[1] for name in apk.namelist() if name.endswith("/" + library)} != expected:
                parser.error("请先构建与签名选项对应的 APK")
    temp = ROOT / "tmp"
    temp.mkdir(exist_ok=True)
    DESTINATION.parent.mkdir(exist_ok=True)
    identity = local_identity()
    with TemporaryDirectory(dir=temp, prefix="sign-phone-") as directory:
        scratch = Path(directory)
        store = scratch / "identity.p12"
        atomic_secret(store, base64.b64decode(identity["store"], validate=True))
        signed = scratch / "phone.apk"
        env = {**os.environ, "FORTUNE_APK_STORE_PASSWORD": identity["password"]}
        command = [str(java), f"-Duser.home={TOOLS / 'home'}", f"-Djava.io.tmpdir={temp}", "-jar", str(signer)]
        subprocess.run([*command, "sign", "--ks", str(store), "--ks-type", "PKCS12", "--ks-key-alias", "fortune-light",
                        "--ks-pass", "env:FORTUNE_APK_STORE_PASSWORD", "--v4-signing-enabled", "false", "--out",
                        str(signed), str(UNSIGNED)], env=env, check=True)
        subprocess.run([*command, "verify", "--verbose", str(signed)], check=True)
        signed.replace(destination)
    print(destination)


if __name__ == "__main__":
    main()
