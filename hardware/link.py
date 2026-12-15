"""Link a TPM-backed laptop test identity with explicit phone approval."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import secrets
import struct
import tempfile
import time

from probe import DOMAIN, android_proof, run

PACKAGE = "dev.syzweft.signingtest"
ACTIVITY = PACKAGE + "/.LinkApproval"
MAGIC = b"SZLINK1\0"
APPROVE = b"syzweft-approve-device-v1\0"
LAYOUT = struct.Struct(">8sQ32s32s32sH")
TPM = "device:/dev/tpmrm0"


def sha256(data):
    return hashlib.sha256(data).digest()


def verify(public, signature, message):
    with tempfile.TemporaryDirectory(prefix="szw-verify-") as folder:
        path = Path(folder)
        for name, value in (("key", public), ("signature", signature), ("message", message)):
            (path / name).write_bytes(value)
        run("openssl", "dgst", "-sha256", "-keyform", "DER", "-verify", str(path / "key"),
            "-signature", str(path / "signature"), str(path / "message"))


def tpm(tool, *args):
    return run(tool, "-T", TPM, *map(str, args))


def sign_on_laptop(state, message, *, create=False):
    with tempfile.TemporaryDirectory(prefix="szw-tpm-link-") as folder:
        stage = Path(folder)
        parent = stage / "parent.ctx"
        key = stage / "key.ctx"
        public_blob = state / "laptop.pub"
        wrapped_blob = state / "laptop.priv"
        tpm("tpm2_createprimary", "-Q", "-R", "-C", "o", "-G", "ecc256", "-g", "sha256", "-c", parent)
        if create:
            tpm("tpm2_create", "-Q", "-R", "-C", parent, "-G", "ecc256:ecdsa-sha256",
                "-a", "fixedtpm|fixedparent|sensitivedataorigin|userwithauth|sign",
                "-u", public_blob, "-r", wrapped_blob)
        tpm("tpm2_load", "-Q", "-R", "-C", parent, "-u", public_blob, "-r", wrapped_blob, "-c", key)
        public = stage / "public.der"
        tpm("tpm2_readpublic", "-Q", "-c", key, "-f", "der", "-o", public)
        signed = stage / "input"
        signed.write_bytes(message(public.read_bytes()))
        signature = stage / "signature.der"
        tpm("tpm2_sign", "-Q", "-c", key, "-g", "sha256", "-s", "ecdsa", "-f", "plain", "-o", signature, signed)
        return public.read_bytes(), signature.read_bytes()


def decode_request(token, phone_key):
    raw = base64.b64decode(token, validate=True)
    if len(raw) <= LAYOUT.size or len(raw) > 384:
        raise ValueError("invalid request length")
    magic, expires, _, transport_id, approver, key_size = LAYOUT.unpack_from(raw)
    stop = LAYOUT.size + key_size
    now = int(time.time())
    if magic != MAGIC or stop >= len(raw) or not key_size:
        raise ValueError("invalid request format")
    if not now < expires <= now + 600:
        raise ValueError("request expired or has an invalid deadline")
    if approver != sha256(phone_key):
        raise ValueError("request names a different approving phone")
    signed = raw[:stop]
    public, signature = raw[LAYOUT.size:stop], raw[stop:]
    verify(public, signature, signed)
    return sha256(signed), transport_id, public


def request(state, device_id, adb):
    transport = bytes.fromhex(device_id)
    if len(transport) != 32:
        raise ValueError("device ID must be the 32-byte hexadecimal Syzweft ID")
    challenge = secrets.token_bytes(32)
    _, phone_key, proof = android_proof(adb, challenge)
    verify(phone_key, proof, DOMAIN + challenge)

    state.mkdir(mode=0o700)
    (state / "approver.der").write_bytes(phone_key)
    nonce = secrets.token_bytes(32)
    expires = int(time.time()) + 300

    def message(public_key):
        return LAYOUT.pack(MAGIC, expires, nonce, transport, sha256(phone_key), len(public_key)) + public_key

    public_key, signature = sign_on_laptop(state, message, create=True)
    token = base64.b64encode(message(public_key) + signature).decode("ascii")
    (state / "request.token").write_text(token)
    digest, _, _ = decode_request(token, phone_key)
    pairing_code = int.from_bytes(digest[:4], "big") % 100_000_000
    print(f"Pairing code {pairing_code:08d}. Request expires in five minutes.")


def show(state, adb):
    token = (state / "request.token").read_text()
    decode_request(token, (state / "approver.der").read_bytes())
    output = run(adb, "-d", "shell", "am", "start", "-S", "-W", "-n", ACTIVITY,
                 "--es", "request", token)
    if "Status: ok" not in output:
        raise RuntimeError(f"approval screen failed to launch: {output.strip()}")


def verify_approval(digest, phone_key, record):
    if record["request_sha256"] != digest.hex():
        raise ValueError("approval references a different request")
    signature = base64.b64decode(record["signature"], validate=True)
    verify(phone_key, signature, APPROVE + digest)


def finish(state, adb):
    phone_key = (state / "approver.der").read_bytes()
    token = (state / "request.token").read_text()
    digest, transport, expected_key = decode_request(token, phone_key)
    destination = state / "approved.json"
    if destination.exists():
        raise ValueError("this linking request is already approved on the laptop")
    try:
        approval = run(adb, "-d", "shell", "run-as", PACKAGE, "cat",
                       f"files/link-approvals/{digest.hex()}.json")
    except RuntimeError as error:
        if "No such file or directory" in str(error):
            raise RuntimeError("Waiting for approval on the phone") from error
        raise
    record = json.loads(approval)
    verify_approval(digest, phone_key, record)

    challenge = b"syzweft-confirm-laptop-key-v1\0" + secrets.token_bytes(32)
    key, proof = sign_on_laptop(state, lambda _: challenge)
    if key != expected_key:
        raise ValueError("the laptop TPM key does not match the approved request")
    verify(key, proof, challenge)

    record["transport_id"] = transport.hex()
    record["request"] = token
    # Stage and publish without overwriting a previously accepted approval.
    with tempfile.NamedTemporaryFile(mode="w", dir=state) as staged:
        json.dump(record, staged)
        staged.flush()
        os.fsync(staged.fileno())
        os.link(staged.name, destination)
    print(f"Laptop linked. Verified phone approval of Syzweft device {transport.hex()}.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    commands = parser.add_subparsers(dest="command", required=True)
    start = commands.add_parser("request")
    start.add_argument("directory", type=Path)
    start.add_argument("--device-id", required=True)
    for command in ("show", "finish"):
        commands.add_parser(command).add_argument("directory", type=Path)
    args = parser.parse_args()
    if args.command == "request":
        request(args.directory, args.device_id, args.adb)
    elif args.command == "show":
        show(args.directory, args.adb)
    else:
        finish(args.directory, args.adb)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError) as error:
        raise SystemExit(str(error))
