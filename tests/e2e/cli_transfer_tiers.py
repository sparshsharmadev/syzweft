#!/usr/bin/env python3
"""Opaque-box CLI, resumable transfer, and Desktop HTTP/IPC boundary E2E suite."""

import argparse
import base64
from contextlib import contextmanager
import fcntl
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import select
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.parse

REPO_ROOT = Path(__file__).resolve().parents[2]
SPEC_MATRIX_PATH = Path(__file__).resolve().parent / "spec_matrix.json"
DEFAULT_TMP_BASE = REPO_ROOT / "target" / "e2e-tmp"

TIMEOUT = 60
PASSPHRASE = "syzweft-e2e-vault-passphrase"
DEVICE_PASSPHRASE = "syzweft-e2e-device-key-phrase"
CHUNK_SIZE = 128 * 1024
RECORD_SIZE = CHUNK_SIZE + 40

MINIMAL_PNG = (
    b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01"
    b"\x08\x02\x00\x00\x00\x90wS\xde\x00\x00\x00\x0cIDATx\x9cc```\x00\x00"
    b"\x00\x04\x00\x01\xf6\x178U\x00\x00\x00\x00IEND\xaeB`\x82"
)


def sha256_bytes(path: Path) -> bytes:
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").digest()


def load_matrix() -> dict:
    with SPEC_MATRIX_PATH.open("r", encoding="utf-8") as f:
        return json.load(f)


class DesktopProcess:
    def __init__(self, bin_path: Path, state_dir: Path):
        self.bin_path = bin_path
        self.state_dir = state_dir
        self.proc = None
        self.host = None
        self.port = None
        self.url = None
        self.token = None

    def start(self):
        self.state_dir.mkdir(parents=True, exist_ok=True)
        self.proc = subprocess.Popen(
            [str(self.bin_path), "--no-open", "--port", "0", "--state", str(self.state_dir)],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        ready, _, _ = select.select([self.proc.stdout], [], [], 20)
        if not ready:
            raise RuntimeError("syzweft-desktop did not emit listening URL within 20s")
        line = self.proc.stdout.readline().strip()
        if "http://" not in line:
            raise RuntimeError(f"Unexpected desktop stdout line: {line!r}")
        self.url = line.split()[-1]
        parsed = urllib.parse.urlparse(self.url)
        self.host = parsed.hostname
        self.port = parsed.port
        status, _, body = self.raw_request("GET", "/", headers={"Host": f"{self.host}:{self.port}"})
        if status != 200:
            raise RuntimeError(f"GET / returned {status}")
        m = re.search(r'const TOKEN = "([0-9a-f]{64})";', body.decode("utf-8", errors="replace"))
        if not m:
            raise RuntimeError("Could not extract session token from GET / HTML")
        self.token = m.group(1)

    def stop(self):
        if self.proc is not None:
            if self.proc.poll() is None:
                self.proc.terminate()
                try:
                    self.proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    self.proc.kill()
                    self.proc.wait(timeout=5)
            for pipe in (self.proc.stdout, self.proc.stderr):
                if pipe:
                    pipe.close()
            self.proc = None

    def raw_request(self, method: str, path: str, body=None, headers=None, timeout: int = 30):
        conn = http.client.HTTPConnection(self.host, self.port, timeout=timeout)
        try:
            req_headers = dict(headers or {})
            conn.request(method, path, body=body, headers=req_headers)
            resp = conn.getresponse()
            data = resp.read()
            resp_headers = {k.lower(): v for k, v in resp.getheaders()}
            return resp.status, resp_headers, data
        finally:
            conn.close()

    def api(self, method: str, path: str, payload=None, raw_body=None, extra_headers=None, token=None, timeout: int = 30):
        headers = {"X-Syzweft-Token": self.token if token is None else token}
        body = raw_body
        if payload is not None:
            body = json.dumps(payload).encode("utf-8")
            headers["Content-Type"] = "application/json"
        if extra_headers:
            headers.update(extra_headers)
        status, resp_headers, data = self.raw_request(method, path, body=body, headers=headers, timeout=timeout)
        parsed = None
        if data:
            try:
                parsed = json.loads(data.decode("utf-8"))
            except Exception:
                parsed = data
        return status, resp_headers, parsed


class Harness:
    def __init__(self, cli_bin: Path, desktop_bin: Path, tmp_dir: Path):
        self.cli_bin = cli_bin
        self.desktop_bin = desktop_bin
        self.root = tmp_dir
        self._procs = []
        self._desktops = []

    def cleanup(self):
        for d in reversed(self._desktops):
            d.stop()
        for p in reversed(self._procs):
            if p.poll() is None:
                p.kill()
            try:
                p.communicate(timeout=5)
            except Exception:
                pass

    @contextmanager
    def desktop(self, name: str):
        d = DesktopProcess(self.desktop_bin, self.root / name)
        self._desktops.append(d)
        d.start()
        try:
            yield d
        finally:
            d.stop()
            if d in self._desktops:
                self._desktops.remove(d)

    def _credentials(self, args, device_phrase=DEVICE_PASSPHRASE, passphrase=None):
        lines = []
        if args and args[0] in {"id", "send", "receive", "retry", "protect-key"}:
            lines.append(device_phrase)
        if passphrase is not None:
            lines.append(passphrase)
        if not lines:
            return list(args), None
        return [*args, "--passphrase-stdin"], "\n".join(lines) + "\n"

    def run_cli(self, device: str, *args, check=True, passphrase=None, device_phrase=DEVICE_PASSPHRASE, global_args=()):
        cmd_args, secret_input = self._credentials(args, device_phrase, passphrase)
        cmd = [str(self.cli_bin), "--state", str(self.root / device), *map(str, global_args), *map(str, cmd_args)]
        return subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            input=secret_input,
            check=check,
            timeout=TIMEOUT,
        )

    def start_cli(self, device: str, *args, passphrase=None, device_phrase=DEVICE_PASSPHRASE, global_args=()):
        cmd_args, secret_input = self._credentials(args, device_phrase, passphrase)
        cmd = [str(self.cli_bin), "--state", str(self.root / device), *map(str, global_args), *map(str, cmd_args)]
        proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stdin=subprocess.PIPE if secret_input is not None else None,
            stderr=subprocess.PIPE,
            text=True,
        )
        self._procs.append(proc)
        if secret_input is not None:
            proc.stdin.write(secret_input)
            proc.stdin.close()
            proc.stdin = None
        return proc

    def stop_proc(self, proc):
        if proc.poll() is None:
            proc.kill()
        return proc.communicate(timeout=TIMEOUT)

    def start_receiver(self, device: str, from_id: str, output: Path, invite_path: Path, passphrase=PASSPHRASE, global_args=()):
        proc = self.start_cli(
            device,
            "receive",
            "--from",
            from_id,
            "--output",
            output,
            passphrase=passphrase,
            global_args=global_args,
        )
        ready, _, _ = select.select([proc.stdout], [], [], TIMEOUT)
        if not ready:
            _, err = self.stop_proc(proc)
            raise AssertionError(f"Receiver did not print invitation within {TIMEOUT}s: {err}")
        invitation = proc.stdout.readline()
        if not invitation.strip():
            _, err = self.stop_proc(proc)
            raise AssertionError(f"Receiver exited before printing invitation: {err}")
        invite_path.write_text(invitation, encoding="utf-8")
        return proc

    @staticmethod
    def header_end(checkpoint: Path) -> int:
        with checkpoint.open("rb") as stream:
            magic = stream.read(8)
            assert magic == b"SZW-RX1\n", f"unexpected checkpoint magic {magic!r}"
            return 12 + int.from_bytes(stream.read(4), "big")

    def checkpoint_offset(self, checkpoint: Path) -> int:
        return (checkpoint.stat().st_size - self.header_end(checkpoint)) // RECORD_SIZE * CHUNK_SIZE

    def prepare_checkpoint(self, alice_id: str, bob_id: str, input_path: Path, output_path: Path, invite_path: Path, *, encrypted: bool = False):
        block = os.urandom(1024 * 1024)
        mb_count = 48 if encrypted else 96
        with input_path.open("wb") as f:
            for _ in range(mb_count):
                f.write(block)
        job = None
        if encrypted:
            job = self.run_cli("alice", "queue", "--to", bob_id, "--input", input_path, passphrase=PASSPHRASE).stdout.strip()
        receiver = self.start_receiver("bob", alice_id, output_path, invite_path)
        if job:
            sender = self.start_cli("alice", "retry", "--job", job, "--invite", invite_path, passphrase=PASSPHRASE)
        else:
            sender = self.start_cli("alice", "send", "--to", bob_id, "--invite", invite_path, "--input", input_path)
        deadline = time.monotonic() + TIMEOUT
        while time.monotonic() < deadline and sender.poll() is None:
            for ckpt in output_path.parent.glob(".syzweft-*.part"):
                if self.checkpoint_offset(ckpt) >= 8 * 1024 * 1024:
                    self.stop_proc(receiver)
                    self.stop_proc(sender)
                    assert not output_path.exists(), "output should not exist before resume finishes"
                    assert self.checkpoint_offset(ckpt) < input_path.stat().st_size
                    return ckpt, job
            time.sleep(0.003)
        self.stop_proc(receiver)
        self.stop_proc(sender)
        raise AssertionError("transfer did not produce >= 8 MiB partial checkpoint")


def assert_in(needle, haystack, msg=""):
    if needle not in haystack:
        raise AssertionError(f"{msg + ': ' if msg else ''}{needle!r} not found in {haystack!r}")


# ---------------- Executable Test Functions ----------------

def test_t1_f10_05(h: Harness):
    with h.desktop("d_media_ranges") as d:
        status, _, snap = d.api("POST", "/api/chat/start", {"passphrase": PASSPHRASE, "network": {"direct_only": True}})
        assert status == 200, snap
        device_id = snap["device_id"]
        payload = MINIMAL_PNG + b"RANGE_PROBE_TAIL_0123456789"
        b64_name = base64.b64encode(b"probe.png").decode("ascii")
        st, _, up = d.api(
            "POST",
            "/api/chat/upload",
            raw_body=payload,
            extra_headers={
                "X-Chat-Target": device_id,
                "X-File-Name": b64_name,
                "Content-Length": str(len(payload)),
            },
        )
        assert st == 200 and "id" in up, (st, up)
        st, _, conv = d.api("POST", "/api/chat", {"action": "conversation", "peer": device_id})
        assert st == 200 and conv["messages"], (st, conv)
        msg = conv["messages"][-1]
        st, _, prep = d.api(
            "POST",
            "/api/chat/media",
            {"target": device_id, "author": msg.get("author"), "id": msg["id"], "outgoing": msg["outgoing"], "allow_large": False},
        )
        assert st == 200 and prep["url"].startswith("/api/chat/media/"), (st, prep)
        ticket_path = prep["url"]

        s200, h200, b200 = d.raw_request("GET", ticket_path)
        assert s200 == 200 and b200 == payload, (s200, len(b200))
        assert h200.get("accept-ranges") == "bytes", h200

        s206, h206, b206 = d.raw_request("GET", ticket_path, headers={"Range": "bytes=1-8"})
        assert s206 == 206 and b206 == payload[1:9], (s206, b206)
        assert h206.get("content-range") == f"bytes 1-8/{len(payload)}", h206

        s_suf, _, b_suf = d.raw_request("GET", ticket_path, headers={"Range": "bytes=-10"})
        assert s_suf == 206 and b_suf == payload[-10:], (s_suf, b_suf)


def test_t1_f11_05(h: Harness):
    alice = h.run_cli("alice", "id").stdout.strip()
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "source.bin"
    out = h.root / "received.szw"
    exp = h.root / "exported.bin"
    inv = h.root / "invite.json"
    src.write_bytes(os.urandom(256 * 1024))

    rx = h.start_receiver("bob", alice, out, inv)
    tx = h.run_cli("alice", "send", "--to", bob, "--invite", inv, "--input", src)
    _, rx_err = rx.communicate(timeout=TIMEOUT)
    assert rx.returncode == 0, rx_err
    assert_in("Peer key exchange: X25519MLKEM768.", tx.stderr)
    assert_in("Peer key exchange: X25519MLKEM768.", rx_err)

    h.run_cli("bob", "export", "--input", out, "--output", exp, passphrase=PASSPHRASE)
    assert sha256_bytes(exp) == sha256_bytes(src)


def test_t1_f20_01(h: Harness):
    alice = h.run_cli("alice", "id").stdout.strip()
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "queued.bin"
    out = h.root / "out.szw"
    exp = h.root / "exp.bin"
    inv = h.root / "inv.json"
    data = b"encrypted-outbox-job-payload-" * 512
    src.write_bytes(data)

    job = h.run_cli("alice", "queue", "--to", bob, "--input", src, passphrase=PASSPHRASE).stdout.strip()
    src.unlink()
    job_dir = h.root / "alice" / "outbox" / job
    assert (job_dir / "payload").read_bytes().startswith(b"age-encryption.org/v1\n")
    assert_in(f"{job}\tpending\t", h.run_cli("alice", "outbox").stdout)

    rx = h.start_receiver("bob", alice, out, inv)
    h.run_cli("alice", "retry", "--job", job, "--invite", inv, passphrase=PASSPHRASE)
    _, rx_err = rx.communicate(timeout=TIMEOUT)
    assert rx.returncode == 0, rx_err
    assert_in(f"{job}\tdelivered\t", h.run_cli("alice", "outbox").stdout)
    assert not (job_dir / "payload").exists()
    h.run_cli("bob", "export", "--input", out, "--output", exp, passphrase=PASSPHRASE)
    assert exp.read_bytes() == data


def test_t1_f20_02(h: Harness):
    alice = h.run_cli("alice", "id").stdout.strip()
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "plain.txt"
    out = h.root / "sealed.szw"
    exp = h.root / "verified.txt"
    inv = h.root / "inv.json"
    marker = b"SECRET_PLAINTEXT_MARKER_NEVER_IN_SZW_" * 256
    src.write_bytes(marker)

    rx = h.start_receiver("bob", alice, out, inv)
    h.run_cli("alice", "send", "--to", bob, "--invite", inv, "--input", src)
    _, rx_err = rx.communicate(timeout=TIMEOUT)
    assert rx.returncode == 0, rx_err
    sealed = out.read_bytes()
    assert sealed.startswith(b"SZW-RX1\n")
    assert marker[:32] not in sealed
    h.run_cli("bob", "export", "--input", out, "--output", exp, passphrase=PASSPHRASE)
    assert sha256_bytes(exp) == sha256_bytes(src)


def test_t1_f20_04(h: Harness):
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "desktop_queue.bin"
    out = h.root / "cli_rx.szw"
    exp = h.root / "cli_exp.bin"
    inv = h.root / "cli_inv.json"
    data = b"Desktop-HTTP-Outbox-to-CLI-" * 1000
    src.write_bytes(data)

    with h.desktop("alice_desk") as d:
        st, _, id_resp = d.api("POST", "/api/identity", {"passphrase": DEVICE_PASSPHRASE})
        assert st == 200, id_resp
        alice_id = id_resp["device_id"]

        st, _, q = d.api("POST", "/api/queue", {"to": bob, "input": str(src), "passphrase": PASSPHRASE})
        assert st == 200 and q["job_id"].startswith("job-"), (st, q)
        job_id = q["job_id"]
        src.unlink()

        st, _, ob = d.api("GET", "/api/outbox")
        assert st == 200 and any(j["id"] == job_id and not j["delivered"] for j in ob["jobs"]), ob

        rx = h.start_receiver("bob", alice_id, out, inv)
        st, _, ret = d.api(
            "POST",
            "/api/retry",
            {
                "job": job_id,
                "invite": inv.read_text(encoding="utf-8"),
                "device_passphrase": DEVICE_PASSPHRASE,
                "outbox_passphrase": PASSPHRASE,
            },
        )
        assert st == 200, (st, ret)
        _, rx_err = rx.communicate(timeout=TIMEOUT)
        assert rx.returncode == 0, rx_err
        h.run_cli("bob", "export", "--input", out, "--output", exp, passphrase=PASSPHRASE)
        assert exp.read_bytes() == data


def test_t1_f20_05(h: Harness):
    seed = bytes.fromhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    expected_id = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
    legacy_dir = h.root / "legacy"
    legacy_dir.mkdir(parents=True, exist_ok=True)
    key_file = legacy_dir / "device.key"
    key_file.write_bytes(seed)

    before = h.run_cli("legacy", "id", check=False)
    assert before.returncode != 0
    assert_in("run protect-key", before.stderr)
    assert key_file.read_bytes() == seed

    mig = h.run_cli("legacy", "protect-key")
    assert_in(expected_id, mig.stdout)
    assert seed not in key_file.read_bytes()
    assert key_file.read_bytes().startswith(b"age-encryption.org/v1\n")
    assert h.run_cli("legacy", "id").stdout.strip() == expected_id
    again = h.run_cli("legacy", "protect-key", check=False)
    assert again.returncode != 0


def test_t2_f02_05(h: Harness):
    with h.desktop("auth_bounds") as d:
        st_no_tok, _, _ = d.raw_request("GET", "/api/status")
        assert st_no_tok == 401, st_no_tok

        st_bad_tok, _, err = d.api("GET", "/api/status", token="0" * 64)
        assert st_bad_tok == 401 and "invalid session token" in err.get("error", ""), (st_bad_tok, err)

        st_bad_host, _, _ = d.raw_request("GET", "/", headers={"Host": "evil.example:8080"})
        assert st_bad_host == 403, st_bad_host

        st_locked, _, err_l = d.api("POST", "/api/chat", {"action": "snapshot"})
        assert st_locked == 423 and "unlock messages first" in err_l.get("error", ""), (st_locked, err_l)

        st_open, _, snap = d.api("POST", "/api/chat/start", {"passphrase": PASSPHRASE})
        assert st_open == 200 and len(snap["device_id"]) == 64, (st_open, snap)

        st_dbl, _, err_d = d.api("POST", "/api/chat/start", {"passphrase": PASSPHRASE})
        assert st_dbl == 400 and "already open" in err_d.get("error", ""), (st_dbl, err_d)


def test_t2_f03_04(h: Harness):
    with h.desktop("scan_bounds") as d:
        # Locked session rejected even with valid 307200-byte payload
        st_locked, _, _ = d.api("POST", "/api/chat/scan", raw_body=b"\x00" * (640 * 480))
        assert st_locked == 400, st_locked

        st_start, _, _ = d.api("POST", "/api/chat/start", {"passphrase": PASSPHRASE})
        assert st_start == 200

        for bad_len in (0, 1024, 640 * 480 - 1, 640 * 480 + 1):
            st_bad, _, _ = d.api("POST", "/api/chat/scan", raw_body=b"\x80" * bad_len)
            assert st_bad == 400, (bad_len, st_bad)

        st_ok, _, res = d.api("POST", "/api/chat/scan", raw_body=b"\xff" * (640 * 480))
        assert st_ok == 200 and res is None, (st_ok, res)


def test_t2_f10_01(h: Harness):
    with h.desktop("range_416") as d:
        st, _, snap = d.api("POST", "/api/chat/start", {"passphrase": PASSPHRASE})
        assert st == 200
        dev_id = snap["device_id"]
        d.api(
            "POST",
            "/api/chat/upload",
            raw_body=MINIMAL_PNG,
            extra_headers={
                "X-Chat-Target": dev_id,
                "X-File-Name": base64.b64encode(b"tiny.png").decode("ascii"),
                "Content-Length": str(len(MINIMAL_PNG)),
            },
        )
        _, _, conv = d.api("POST", "/api/chat", {"action": "conversation", "peer": dev_id})
        msg = conv["messages"][-1]
        _, _, prep = d.api(
            "POST",
            "/api/chat/media",
            {"target": dev_id, "author": msg.get("author"), "id": msg["id"], "outgoing": msg["outgoing"], "allow_large": False},
        )
        ticket = prep["url"]
        for bad_range in ("bytes=99999999-", "bytes=10-2", "bytes=0-1,2-3"):
            st_r, hdr_r, _ = d.raw_request("GET", ticket, headers={"Range": bad_range})
            assert st_r == 416, (bad_range, st_r)
            assert hdr_r.get("content-range") == f"bytes */{len(MINIMAL_PNG)}", hdr_r


def test_t2_f10_02(h: Harness):
    with h.desktop("ticket_lock_404") as d:
        st, _, snap = d.api("POST", "/api/chat/start", {"passphrase": PASSPHRASE})
        assert st == 200
        dev_id = snap["device_id"]
        d.api(
            "POST",
            "/api/chat/upload",
            raw_body=MINIMAL_PNG,
            extra_headers={
                "X-Chat-Target": dev_id,
                "X-File-Name": base64.b64encode(b"secret.png").decode("ascii"),
                "Content-Length": str(len(MINIMAL_PNG)),
            },
        )
        _, _, conv = d.api("POST", "/api/chat", {"action": "conversation", "peer": dev_id})
        msg = conv["messages"][-1]
        _, _, prep = d.api(
            "POST",
            "/api/chat/media",
            {"target": dev_id, "author": msg.get("author"), "id": msg["id"], "outgoing": msg["outgoing"], "allow_large": False},
        )
        ticket = prep["url"]
        st_pre, _, _ = d.raw_request("GET", ticket)
        assert st_pre == 200

        st_lock, _, _ = d.api("POST", "/api/chat/lock")
        assert st_lock == 200
        st_post, _, _ = d.raw_request("GET", ticket)
        assert st_post == 404, st_post


def test_t2_f11_01(h: Harness):
    alice = h.run_cli("alice", "id").stdout.strip()
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "big.bin"
    out = h.root / "rx.szw"
    exp = h.root / "exp.bin"
    inv = h.root / "inv.json"

    ckpt, _ = h.prepare_checkpoint(alice, bob, src, out, inv, encrypted=False)
    saved = h.checkpoint_offset(ckpt)
    assert saved >= 8 * 1024 * 1024

    rx = h.start_receiver("bob", alice, out, inv)
    tx = h.run_cli("alice", "send", "--to", bob, "--invite", inv, "--input", src)
    _, rx_err = rx.communicate(timeout=TIMEOUT)
    assert rx.returncode == 0, rx_err
    assert_in(f"{saved} reused", tx.stderr)
    assert_in(f"{src.stat().st_size - saved} sent", tx.stderr)
    h.run_cli("bob", "export", "--input", out, "--output", exp, passphrase=PASSPHRASE)
    assert sha256_bytes(exp) == sha256_bytes(src)


def test_t2_f11_02(h: Harness):
    alice = h.run_cli("alice", "id").stdout.strip()
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "big_enc.bin"
    out = h.root / "rx_enc.szw"
    exp = h.root / "exp_enc.bin"
    inv = h.root / "inv_enc.json"

    ckpt, job = h.prepare_checkpoint(alice, bob, src, out, inv, encrypted=True)
    second_record = h.header_end(ckpt) + RECORD_SIZE
    with ckpt.open("r+b") as f:
        f.seek(second_record)
        orig = f.read(1)[0]
        f.seek(second_record)
        f.write(bytes([orig ^ 1]))

    rx = h.start_receiver("bob", alice, out, inv)
    tx = h.run_cli("alice", "retry", "--job", job, "--invite", inv, passphrase=PASSPHRASE)
    _, rx_err = rx.communicate(timeout=TIMEOUT)
    assert rx.returncode == 0, rx_err
    assert_in(f"{CHUNK_SIZE} reused", tx.stderr)
    assert_in(f"{src.stat().st_size - CHUNK_SIZE} sent", tx.stderr)
    h.run_cli("bob", "export", "--input", out, "--output", exp, passphrase=PASSPHRASE)
    assert sha256_bytes(exp) == sha256_bytes(src)


def test_t2_f11_03(h: Harness):
    with h.desktop("upload_4gb") as d:
        st, _, snap = d.api("POST", "/api/chat/start", {"passphrase": PASSPHRASE})
        assert st == 200
        dev_id = snap["device_id"]
        # Send raw HTTP request claiming Content-Length > 4 GiB; server rejects before reading body.
        oversized = 4 * 1024 * 1024 * 1024 + 1
        with socket.create_connection((d.host, d.port), timeout=10) as sock:
            req = (
                f"POST /api/chat/upload HTTP/1.1\r\n"
                f"Host: {d.host}:{d.port}\r\n"
                f"X-Syzweft-Token: {d.token}\r\n"
                f"X-Chat-Target: {dev_id}\r\n"
                f"X-File-Name: {base64.b64encode(b'huge.bin').decode('ascii')}\r\n"
                f"Content-Length: {oversized}\r\n"
                f"Connection: close\r\n\r\n"
            ).encode("ascii")
            sock.sendall(req)
            resp = b""
            while True:
                chunk = sock.recv(4096)
                if not chunk:
                    break
                resp += chunk
                if b"}" in resp:
                    break
        text = resp.decode("utf-8", errors="replace")
        assert "400 Bad Request" in text, text
        assert "larger than 4 GB" in text, text


def test_t2_f14_01(h: Harness):
    alice = h.run_cli("alice", "id").stdout.strip()
    res = h.run_cli("alice", "id", global_args=("--relay-url", "http://example.invalid/"), check=False)
    assert res.returncode != 0
    assert_in("HTTPS", res.stderr)

    with h.desktop("relay_http") as d:
        st, _, err = d.api(
            "POST",
            "/api/chat/start",
            {"passphrase": PASSPHRASE, "network": {"direct_only": False, "relay_url": "http://example.invalid/"}},
        )
        assert st == 400 and "HTTPS" in err.get("error", ""), (st, err)
        assert len(alice) == 64


def test_t2_f14_02(h: Harness):
    h.run_cli("alice", "id")
    bad_urls = [
        "https://user:pass@relay.invalid/",
        "https://relay.invalid/?token=1",
        "https://relay.invalid/#frag",
    ]
    for url in bad_urls:
        res = h.run_cli("alice", "id", global_args=("--relay-url", url), check=False)
        assert res.returncode != 0, url
        assert_in("omit credentials, queries, and fragments", res.stderr)


def test_t2_f14_03(h: Harness):
    h.run_cli("alice", "id")
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "f.bin"
    src.write_bytes(b"relay-mismatch-data")
    job = h.run_cli("alice", "queue", "--to", bob, "--input", src, passphrase=PASSPHRASE).stdout.strip()
    inv = h.root / "relay_inv.json"
    inv.write_text(json.dumps({"id": bob, "addrs": [{"Relay": "https://example.invalid/"}]}), encoding="utf-8")

    missing = h.run_cli("alice", "retry", "--job", job, "--invite", inv, check=False)
    assert missing.returncode != 0
    assert_in("set --relay-url", missing.stderr)

    mismatch = h.run_cli(
        "alice",
        "retry",
        "--job",
        job,
        "--invite",
        inv,
        global_args=("--relay-url", "https://other.invalid/"),
        check=False,
    )
    assert mismatch.returncode != 0
    assert_in("different relay from the configured", mismatch.stderr)


def test_t2_f14_05(h: Harness):
    alice = h.run_cli("alice", "id").stdout.strip()
    bob = h.run_cli("bob", "id").stdout.strip()
    outsider = h.run_cli("outsider", "id").stdout.strip()
    src = h.root / "approved.bin"
    out = h.root / "approved.szw"
    inv = h.root / "approved_inv.json"
    src.write_bytes(b"strict-x25519mlkem768-and-endpoint-gate")

    rx = h.start_receiver("bob", alice, out, inv)
    wrong_to = h.run_cli("alice", "send", "--to", outsider, "--invite", inv, "--input", src, check=False)
    assert wrong_to.returncode != 0
    assert_in("approved receiver", wrong_to.stderr)

    wrong_from = h.run_cli("outsider", "send", "--to", bob, "--invite", inv, "--input", src, check=False)
    assert wrong_from.returncode != 0
    assert not out.exists()

    tx = h.run_cli("alice", "send", "--to", bob, "--invite", inv, "--input", src)
    _, rx_err = rx.communicate(timeout=TIMEOUT)
    assert rx.returncode == 0, rx_err
    assert_in("Peer key exchange: X25519MLKEM768.", tx.stderr)


def test_t2_f20_01(h: Harness):
    h.run_cli("alice", "id")
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "p.bin"
    out = h.root / "o.szw"
    inv = h.root / "i.json"
    src.write_bytes(b"outbox-wrong-passphrase")
    job = h.run_cli("alice", "queue", "--to", bob, "--input", src, passphrase=PASSPHRASE).stdout.strip()

    rx = h.start_receiver("bob", h.run_cli("alice", "id").stdout.strip(), out, inv)
    wrong = h.run_cli("alice", "retry", "--job", job, "--invite", inv, passphrase="wrong-outbox-phrase", check=False)
    h.stop_proc(rx)
    assert wrong.returncode != 0
    assert_in("unlock outbox snapshot", wrong.stderr)
    assert_in(f"{job}\tpending\t", h.run_cli("alice", "outbox").stdout)
    assert not out.exists()


def test_t2_f20_02(h: Harness):
    alice = h.run_cli("alice", "id").stdout.strip()
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "p.bin"
    out = h.root / "o.szw"
    dest = h.root / "should_not_exist.bin"
    inv = h.root / "i.json"
    src.write_bytes(b"sealed-wrong-passphrase")

    rx = h.start_receiver("bob", alice, out, inv)
    h.run_cli("alice", "send", "--to", bob, "--invite", inv, "--input", src)
    rx.communicate(timeout=TIMEOUT)

    bad = h.run_cli("bob", "export", "--input", out, "--output", dest, passphrase="wrong-export-phrase", check=False)
    assert bad.returncode != 0
    assert_in("unlock sealed file", bad.stderr)
    assert not dest.exists()


def test_t2_f20_03(h: Harness):
    alice = h.run_cli("alice", "id").stdout.strip()
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "tamper.bin"
    out = h.root / "tamper.szw"
    dest = h.root / "dest.bin"
    inv = h.root / "inv.json"
    src.write_bytes(b"tamper-check-" * 200)

    job = h.run_cli("alice", "queue", "--to", bob, "--input", src, passphrase=PASSPHRASE).stdout.strip()
    rx1 = h.start_receiver("bob", alice, out, inv)
    payload_path = h.root / "alice" / "outbox" / job / "payload"
    pbytes = payload_path.read_bytes()
    payload_path.write_bytes(pbytes[:-1] + bytes([pbytes[-1] ^ 1]))
    bad_job = h.run_cli("alice", "retry", "--job", job, "--invite", inv, passphrase=PASSPHRASE, check=False)
    h.stop_proc(rx1)
    assert bad_job.returncode != 0
    assert not out.exists()

    rx2 = h.start_receiver("bob", alice, out, inv)
    h.run_cli("alice", "send", "--to", bob, "--invite", inv, "--input", src)
    rx2.communicate(timeout=TIMEOUT)
    sealed = out.read_bytes()
    out.write_bytes(sealed[:-1] + bytes([sealed[-1] ^ 1]))
    bad_szw = h.run_cli("bob", "export", "--input", out, "--output", dest, passphrase=PASSPHRASE, check=False)
    assert bad_szw.returncode != 0
    assert_in("failed authentication", bad_szw.stderr)
    assert not dest.exists()


def test_t2_f20_04(h: Harness):
    alice = h.run_cli("alice", "id").stdout.strip()
    bob = h.run_cli("bob", "id").stdout.strip()
    out = h.root / "existing.szw"
    out.write_bytes(b"preserve-me")
    rx_fail = h.run_cli("bob", "receive", "--from", alice, "--output", out, passphrase=PASSPHRASE, check=False)
    assert rx_fail.returncode != 0
    assert_in("output already exists", rx_fail.stderr)
    assert out.read_bytes() == b"preserve-me"

    src = h.root / "src.bin"
    src.write_bytes(b"real-data")
    real_szw = h.root / "real.szw"
    inv = h.root / "inv.json"
    rx = h.start_receiver("bob", alice, real_szw, inv)
    h.run_cli("alice", "send", "--to", bob, "--invite", inv, "--input", src)
    rx.communicate(timeout=TIMEOUT)

    exp_existing = h.root / "existing_export.bin"
    exp_existing.write_bytes(b"keep-export")
    exp_fail = h.run_cli("bob", "export", "--input", real_szw, "--output", exp_existing, passphrase=PASSPHRASE, check=False)
    assert exp_fail.returncode != 0
    assert exp_existing.read_bytes() == b"keep-export"


def test_t2_f20_05(h: Harness):
    alice = h.run_cli("alice", "id").stdout.strip()
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "lock.bin"
    out = h.root / "lock.szw"
    inv = h.root / "lock_inv.json"
    src.write_bytes(b"flock-test-payload")
    job = h.run_cli("alice", "queue", "--to", bob, "--input", src, passphrase=PASSPHRASE).stdout.strip()
    job_dir = h.root / "alice" / "outbox" / job

    rx1 = h.start_receiver("bob", alice, out, inv)
    with (job_dir / "lock").open("r+b") as guard:
        fcntl.flock(guard, fcntl.LOCK_EX | fcntl.LOCK_NB)
        busy = h.run_cli("alice", "retry", "--job", job, "--invite", inv, passphrase=PASSPHRASE, check=False)
        assert busy.returncode != 0
        assert_in("already in use", busy.stderr)
    h.run_cli("alice", "retry", "--job", job, "--invite", inv, passphrase=PASSPHRASE)
    rx1.communicate(timeout=TIMEOUT)

    dup = h.run_cli("alice", "retry", "--job", job, "--invite", inv, passphrase=PASSPHRASE, check=False)
    assert dup.returncode != 0
    assert_in("already delivered", dup.stderr)


def test_t3_13(h: Harness):
    src = h.root / "t3_13.bin"
    out = h.root / "t3_13.szw"
    exp = h.root / "t3_13_out.bin"
    inv = h.root / "t3_13_inv.json"
    payload = os.urandom(512 * 1024)
    src.write_bytes(payload)

    with h.desktop("alice_d") as da, h.desktop("bob_d") as db:
        _, _, ida = da.api("POST", "/api/identity", {"passphrase": DEVICE_PASSPHRASE})
        _, _, idb = db.api("POST", "/api/identity", {"passphrase": DEVICE_PASSPHRASE})
        alice_id, bob_id = ida["device_id"], idb["device_id"]

        st, _, q = da.api("POST", "/api/queue", {"to": bob_id, "input": str(src), "passphrase": PASSPHRASE})
        assert st == 200
        job_id = q["job_id"]
        st, _, ob = da.api("GET", "/api/outbox")
        assert st == 200 and any(j["id"] == job_id and not j["delivered"] for j in ob["jobs"])

        rx = h.start_receiver("bob_d", alice_id, out, inv)
        st, _, _ = da.api(
            "POST",
            "/api/retry",
            {
                "job": job_id,
                "invite": inv.read_text(encoding="utf-8"),
                "device_passphrase": DEVICE_PASSPHRASE,
                "outbox_passphrase": PASSPHRASE,
            },
        )
        assert st == 200
        _, rx_err = rx.communicate(timeout=TIMEOUT)
        assert rx.returncode == 0, rx_err

        st, _, exp_res = db.api("POST", "/api/export", {"input": str(out), "output": str(exp), "passphrase": PASSPHRASE})
        assert st == 200, exp_res
        assert sha256_bytes(exp) == sha256_bytes(src)


def test_t3_22(h: Harness):
    h.run_cli("alice", "id")
    bob = h.run_cli("bob", "id").stdout.strip()
    src = h.root / "relay_probe.bin"
    src.write_bytes(b"preserve-job-on-relay-probe")
    job = h.run_cli("alice", "queue", "--to", bob, "--input", src, passphrase=PASSPHRASE).stdout.strip()
    inv = h.root / "relay_probe_inv.json"

    with socket.socket(socket.AF_INET) as relay:
        relay.bind(("127.0.0.1", 0))
        relay.listen()
        relay.settimeout(10)
        url = f"https://127.0.0.1:{relay.getsockname()[1]}/"
        inv.write_text(json.dumps({"id": bob, "addrs": [{"Relay": url}]}), encoding="utf-8")

        mismatch = h.run_cli(
            "alice", "retry", "--job", job, "--invite", inv,
            passphrase=PASSPHRASE, global_args=("--relay-url", "https://other.invalid/"), check=False,
        )
        assert mismatch.returncode != 0
        assert_in("different relay from the configured", mismatch.stderr)

        sender = h.start_cli("alice", "retry", "--job", job, "--invite", inv, passphrase=PASSPHRASE, global_args=("--relay-url", url))
        conn, _ = relay.accept()
        with conn:
            conn.settimeout(10)
            assert conn.recv(1) == b"\x16"
        h.stop_proc(sender)

    assert_in(f"{job}\tpending\t", h.run_cli("alice", "outbox").stdout)


def test_t4_08(h: Harness):
    src = h.root / "t4_08_large.bin"
    out = h.root / "t4_08.szw"
    exp = h.root / "t4_08_exported.bin"
    inv = h.root / "t4_08_inv.json"
    block = os.urandom(1024 * 1024)
    with src.open("wb") as f:
        for _ in range(48):
            f.write(block)
    expected_digest = sha256_bytes(src)

    with h.desktop("t4_alice") as da, h.desktop("t4_bob") as db:
        _, _, ida = da.api("POST", "/api/identity", {"passphrase": DEVICE_PASSPHRASE})
        _, _, idb = db.api("POST", "/api/identity", {"passphrase": DEVICE_PASSPHRASE})
        alice_id, bob_id = ida["device_id"], idb["device_id"]

        st, _, q = da.api("POST", "/api/queue", {"to": bob_id, "input": str(src), "passphrase": PASSPHRASE})
        assert st == 200
        job_id = q["job_id"]
        src.unlink()

        rx1 = h.start_receiver("t4_bob", alice_id, out, inv)
        tx1 = h.start_cli("t4_alice", "retry", "--job", job_id, "--invite", inv, passphrase=PASSPHRASE)
        ckpt = None
        deadline = time.monotonic() + TIMEOUT
        while time.monotonic() < deadline and tx1.poll() is None:
            for c in h.root.glob(".syzweft-*.part"):
                if h.checkpoint_offset(c) >= 8 * 1024 * 1024:
                    ckpt = c
                    break
            if ckpt:
                break
            time.sleep(0.003)
        h.stop_proc(rx1)
        h.stop_proc(tx1)
        assert ckpt is not None, "did not reach >= 8 MiB checkpoint"

        # Corrupt 2nd record to verify authenticated prefix rewind on resume
        second = h.header_end(ckpt) + RECORD_SIZE
        with ckpt.open("r+b") as f:
            f.seek(second)
            b0 = f.read(1)[0]
            f.seek(second)
            f.write(bytes([b0 ^ 1]))

        rx2 = h.start_receiver("t4_bob", alice_id, out, inv)
        st, _, ret = da.api(
            "POST",
            "/api/retry",
            {
                "job": job_id,
                "invite": inv.read_text(encoding="utf-8"),
                "device_passphrase": DEVICE_PASSPHRASE,
                "outbox_passphrase": PASSPHRASE,
            },
            timeout=TIMEOUT,
        )
        assert st == 200, (st, ret)
        _, rx_err = rx2.communicate(timeout=TIMEOUT)
        assert rx2.returncode == 0, rx_err

        st, _, ob = da.api("GET", "/api/outbox")
        assert st == 200 and any(j["id"] == job_id and j["delivered"] for j in ob["jobs"]), ob

        st, _, exp_res = db.api("POST", "/api/export", {"input": str(out), "output": str(exp), "passphrase": PASSPHRASE})
        assert st == 200, exp_res
        assert sha256_bytes(exp) == expected_digest


TESTS = {
    "T1-F10-05": test_t1_f10_05,
    "T1-F11-05": test_t1_f11_05,
    "T1-F20-01": test_t1_f20_01,
    "T1-F20-02": test_t1_f20_02,
    "T1-F20-04": test_t1_f20_04,
    "T1-F20-05": test_t1_f20_05,
    "T2-F02-05": test_t2_f02_05,
    "T2-F03-04": test_t2_f03_04,
    "T2-F10-01": test_t2_f10_01,
    "T2-F10-02": test_t2_f10_02,
    "T2-F11-01": test_t2_f11_01,
    "T2-F11-02": test_t2_f11_02,
    "T2-F11-03": test_t2_f11_03,
    "T2-F14-01": test_t2_f14_01,
    "T2-F14-02": test_t2_f14_02,
    "T2-F14-03": test_t2_f14_03,
    "T2-F14-05": test_t2_f14_05,
    "T2-F20-01": test_t2_f20_01,
    "T2-F20-02": test_t2_f20_02,
    "T2-F20-03": test_t2_f20_03,
    "T2-F20-04": test_t2_f20_04,
    "T2-F20-05": test_t2_f20_05,
    "T3-13": test_t3_13,
    "T3-22": test_t3_22,
    "T4-08": test_t4_08,
}


def main() -> int:
    parser = argparse.ArgumentParser(description="Syzweft CLI & HTTP/IPC E2E Tier Runner")
    parser.add_argument("--mode", choices=["dry-run", "baseline", "full"], default="full")
    parser.add_argument("--tier", choices=["1", "2", "3", "4", "all"], default="all")
    parser.add_argument("--filter", default="")
    parser.add_argument("--profile", choices=["debug", "release"], default="debug")
    parser.add_argument("--report", default="")
    parser.add_argument("--with-cargo-test", action="store_true")
    args = parser.parse_args()

    matrix = load_matrix()
    expected_entries = [t for t in matrix["tests"] if t.get("runner") == "cli_transfer_tiers.py"]
    expected_ids = {t["id"] for t in expected_entries}
    registered_ids = set(TESTS.keys())
    missing = sorted(expected_ids - registered_ids)
    extra = sorted(registered_ids - expected_ids)
    if missing or extra:
        print(f"ERROR: spec_matrix parity mismatch for cli_transfer_tiers.py: missing={missing}, extra={extra}", file=sys.stderr)
        return 2

    cli_bin = REPO_ROOT / "target" / args.profile / "syzweft"
    desktop_bin = REPO_ROOT / "target" / args.profile / "syzweft-desktop"

    selected = []
    for entry in expected_entries:
        if args.tier != "all" and str(entry["tier"]) != args.tier:
            continue
        if args.filter and args.filter.lower() not in f"{entry['id']} {entry['feature']} {entry['title']}".lower():
            continue
        selected.append(entry)

    if args.mode == "dry-run":
        ok = cli_bin.is_file() and desktop_bin.is_file()
        report = {
            "runner": "cli_transfer_tiers.py",
            "mode": args.mode,
            "profile": args.profile,
            "cli_bin": str(cli_bin),
            "cli_bin_exists": cli_bin.is_file(),
            "desktop_bin": str(desktop_bin),
            "desktop_bin_exists": desktop_bin.is_file(),
            "matrix_count": len(expected_entries),
            "selected_count": len(selected),
            "parity_ok": True,
            "passed": len(selected) if ok else 0,
            "failed": 0 if ok else len(selected),
            "results": [{"id": e["id"], "tier": e["tier"], "feature": e["feature"], "status": "dry-run-ok"} for e in selected],
        }
        if args.report:
            Path(args.report).parent.mkdir(parents=True, exist_ok=True)
            Path(args.report).write_text(json.dumps(report, indent=2), encoding="utf-8")
        print(f"[cli_transfer_tiers] dry-run ok: {len(selected)}/{len(expected_entries)} CLI/HTTP tests verified against spec_matrix.json; bins={ok}")
        return 0 if ok else 1

    if not cli_bin.is_file() or not desktop_bin.is_file():
        print(f"ERROR: Missing binaries: cli={cli_bin} ({cli_bin.is_file()}), desktop={desktop_bin} ({desktop_bin.is_file()})", file=sys.stderr)
        return 2

    results = []
    passed = 0
    failed = 0
    DEFAULT_TMP_BASE.mkdir(parents=True, exist_ok=True)

    for entry in selected:
        tid = entry["id"]
        t0 = time.monotonic()
        tmp_dir = Path(tempfile.mkdtemp(prefix=f"cli-{tid}-", dir=str(DEFAULT_TMP_BASE)))
        h = Harness(cli_bin, desktop_bin, tmp_dir)
        try:
            TESTS[tid](h)
            status = "passed"
            err_msg = None
            passed += 1
            print(f"PASS {tid} ({time.monotonic() - t0:.2f}s) - {entry['title']}")
        except Exception as exc:
            status = "failed"
            err_msg = f"{type(exc).__name__}: {exc}"
            failed += 1
            print(f"FAIL {tid} ({time.monotonic() - t0:.2f}s) - {err_msg}", file=sys.stderr)
        finally:
            h.cleanup()
            shutil.rmtree(tmp_dir, ignore_errors=True)
        results.append({
            "id": tid,
            "tier": entry["tier"],
            "feature": entry["feature"],
            "title": entry["title"],
            "status": status,
            "duration_s": round(time.monotonic() - t0, 3),
            "error": err_msg,
        })

    cargo_result = None
    if args.with_cargo_test:
        t0 = time.monotonic()
        proc = subprocess.run(
            ["cargo", "test", "--locked", "--lib", "--bins", "--test", "chat"],
            cwd=str(REPO_ROOT),
            capture_output=True,
            text=True,
            timeout=300,
        )
        cargo_result = {
            "returncode": proc.returncode,
            "duration_s": round(time.monotonic() - t0, 3),
            "stdout_tail": proc.stdout[-2000:],
            "stderr_tail": proc.stderr[-2000:],
        }
        if proc.returncode != 0:
            failed += 1
            print(f"FAIL cargo test (rc={proc.returncode}):\n{proc.stderr[-1000:]}", file=sys.stderr)
        else:
            print(f"PASS cargo test ({cargo_result['duration_s']:.2f}s)")

    report = {
        "runner": "cli_transfer_tiers.py",
        "mode": args.mode,
        "profile": args.profile,
        "selected_count": len(selected),
        "passed": passed,
        "failed": failed,
        "cargo_test": cargo_result,
        "results": results,
    }
    if args.report:
        Path(args.report).parent.mkdir(parents=True, exist_ok=True)
        Path(args.report).write_text(json.dumps(report, indent=2), encoding="utf-8")

    print(f"[cli_transfer_tiers] Summary: {passed} passed, {failed} failed (total {len(selected)})")
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
