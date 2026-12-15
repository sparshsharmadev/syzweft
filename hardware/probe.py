"""Run the Syzweft signing prototype and verify a fresh challenge with OpenSSL."""

import argparse
import base64
import hashlib
import json
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time

DOMAIN = b"syzweft-device-proof-v1\x00"
INSTRUMENTATION = "dev.syzweft.signingtest/.SigningTest"


def run(*command):
    result = subprocess.run(command, capture_output=True, text=True, timeout=25)
    if result.returncode:
        raise RuntimeError(f"{command[0]} failed: {result.stderr.strip()}")
    return result.stdout


def verify(directory, public_key, key_format, signature, challenge):
    message_path = directory / "challenge"
    signature_path = directory / "signature.der"
    key_path = directory / "public.key"
    key_path.write_bytes(public_key)
    signature_path.write_bytes(signature)
    command = (
        "openssl", "dgst", "-sha256", "-keyform", key_format, "-verify", str(key_path),
        "-signature", str(signature_path), str(message_path),
    )
    message_path.write_bytes(DOMAIN + challenge)
    run(*command)

    wrong = bytes([challenge[0] ^ 1]) + challenge[1:]
    message_path.write_bytes(DOMAIN + wrong)
    result = subprocess.run(command, capture_output=True, text=True, timeout=10)
    if result.returncode != 1 or "Verification failure" not in result.stdout:
        raise RuntimeError(f"tampered challenge check did not fail as expected: {result.stderr}")


def android_proof(adb, challenge):
    output = run(
        adb, "-d", "shell", "am", "instrument", "-w",
        "-e", "challenge", challenge.hex(), INSTRUMENTATION,
    )
    proof = next((line.partition("=")[2] for line in output.splitlines()
                  if line.startswith("INSTRUMENTATION_RESULT: proof=")), None)
    if not proof:
        raise RuntimeError(f"Android did not produce a signing proof: {output.strip()}")
    result = json.loads(proof)
    if result["security_level"] not in {"TEE", "StrongBox"}:
        raise RuntimeError("Android reported a non-hardware key")
    return (
        result["security_level"],
        base64.b64decode(result["public_key"], validate=True),
        base64.b64decode(result["signature"], validate=True),
    )


def android(adb, public_key_out=None):
    with tempfile.TemporaryDirectory(prefix="syzweft-android-proof-") as home:
        directory = Path(home)
        public_key = None
        for _ in range(2):
            challenge = secrets.token_bytes(32)
            level, key, signature = android_proof(adb, challenge)
            if public_key is not None and key != public_key:
                raise RuntimeError("Android did not reuse the original key")
            public_key = key
            verify(directory, key, "DER", signature, challenge)

    fingerprint = hashlib.sha256(public_key).hexdigest()
    if public_key_out is not None:
        with public_key_out.open("xb") as output:
            output.write(public_key)
    print(f"Android Keystore {level}: two fresh signatures verified, altered challenges rejected.")
    print(f"Public key SHA-256: {fingerprint}")


def tpm_proof(directory, tcti, backend):
    def tpm(tool, *args):
        return run(tool, "-T", tcti, *map(str, args))

    tpm("tpm2_getcap", "properties-fixed")
    context = directory / "primary.ctx"
    pem = directory / "public.pem"
    # Use a temporary primary under the null hierarchy. No persistent handle,
    # owner authorization, provisioning, or system-wide flush is needed.
    details = tpm(
        "tpm2_createprimary", "-C", "n", "-G", "ecc256:ecdsa-sha256", "-g", "sha256",
        "-a", "fixedtpm|fixedparent|sensitivedataorigin|userwithauth|sign",
        "-c", context, "-f", "pem", "-o", pem, "-R",
    )
    flags = re.search(r"attributes:\s*\n\s*value:\s*([^\n]+)", details)
    required = {"fixedtpm", "fixedparent", "sensitivedataorigin", "sign"}
    if not flags or not required.issubset(set(flags[1].strip().split("|"))):
        raise RuntimeError("TPM did not report the expected key attributes")

    key = pem.read_bytes()
    for _ in range(2):
        challenge = secrets.token_bytes(32)
        message = directory / "payload"
        signature = directory / "tpm-signature.der"
        message.write_bytes(DOMAIN + challenge)
        tpm("tpm2_sign", "-c", context, "-g", "sha256", "-s", "ecdsa", "-f", "plain", "-o", signature, message)
        verify(directory, key, "PEM", signature.read_bytes(), challenge)
    print(f"{backend}: two fresh signatures verified, altered challenges rejected.")


def simulator():
    with tempfile.TemporaryDirectory(prefix="szw-tpm-") as home:
        directory = Path(home)
        socket = directory / "tpm"
        process = subprocess.Popen([
            "swtpm", "socket", "--tpm2", "--tpmstate", f"dir={home}",
            "--ctrl", f"type=unixio,path={socket}.ctrl", "--server", f"type=unixio,path={socket}",
            "--flags", "not-need-init,startup-clear",
        ], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            for _ in range(50):
                if socket.exists():
                    break
                if process.poll() is not None:
                    raise RuntimeError("software TPM exited during startup")
                time.sleep(0.1)
            else:
                raise RuntimeError("software TPM did not start")
            tpm_proof(directory, f"swtpm:path={socket}", "Software TPM (simulator)")
        finally:
            if process.poll() is None:
                process.terminate()
            process.wait(timeout=5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="backend", required=True)
    phone = commands.add_parser("android", help="test the installed Android instrumentation APK")
    phone.add_argument("--adb", default="adb")
    phone.add_argument("--public-key-out", type=Path, help="write the verified phone public key as DER")
    commands.add_parser("tpm", help="test the physical TPM at /dev/tpmrm0")
    commands.add_parser("simulator", help="test the TPM workflow without hardware")
    args = parser.parse_args()

    if args.backend == "android":
        android(args.adb, args.public_key_out)
    elif args.backend == "simulator":
        simulator()
    else:
        with tempfile.TemporaryDirectory(prefix="syzweft-tpm-proof-") as home:
            tpm_proof(Path(home), "device:/dev/tpmrm0", "Fedora physical TPM")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
        raise SystemExit(str(error))
