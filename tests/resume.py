"""Exercise the Linux command-line binary after cargo build --locked."""

import fcntl
import hashlib
import json
import os
from pathlib import Path
import select
import socket
import subprocess
import tempfile
import time
import unittest

BINARY = Path(__file__).resolve().parents[1] / "target" / "debug" / "syzweft"
TIMEOUT = 60
PASSPHRASE = "syzweft automation fixture only"
DEVICE_PASSPHRASE = "distinct device key fixture phrase"
CHUNK_SIZE = 128 * 1024
RECORD_SIZE = CHUNK_SIZE + 40


def checksum(path):
    with path.open("rb") as contents:
        return hashlib.file_digest(contents, "sha256").digest()


class SyzweftTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.alice = self.run_command("alice", "id").stdout.strip()
        self.bob = self.run_command("bob", "id").stdout.strip()
        self.output = self.root / "received.szw"
        self.input = self.root / "source.bin"
        self.invite = self.root / "invite.json"

    def command(self, device, *args):
        return [str(BINARY), "--state", str(self.root / device), *map(str, args)]

    def credentials(self, args, device_phrase, passphrase):
        lines = []
        if args[0] in {"id", "send", "receive", "retry", "protect-key"}:
            lines.append(device_phrase)
        if passphrase is not None:
            lines.append(passphrase)
        if not lines:
            return args, None
        return (*args, "--passphrase-stdin"), "\n".join(lines) + "\n"

    def run_command(self, device, *args, check=True, passphrase=None, device_phrase=DEVICE_PASSPHRASE):
        args, secret_input = self.credentials(args, device_phrase, passphrase)
        return subprocess.run(
            self.command(device, *args), capture_output=True, text=True,
            input=secret_input, check=check, timeout=TIMEOUT,
        )

    @staticmethod
    def stop(process):
        if process.poll() is None:
            process.kill()
        process.communicate(timeout=TIMEOUT)

    def start(self, device, *args, passphrase=None):
        args, secret_input = self.credentials(args, DEVICE_PASSPHRASE, passphrase)
        process = subprocess.Popen(
            self.command(device, *args), stdout=subprocess.PIPE,
            stdin=subprocess.PIPE if secret_input is not None else None,
            stderr=subprocess.PIPE, text=True,
        )
        self.addCleanup(self.stop, process)
        if secret_input is not None:
            process.stdin.write(secret_input)
            process.stdin.close()
            process.stdin = None
        return process

    def receiver(self, passphrase=PASSPHRASE):
        receiver = self.start(
            "bob", "receive", "--from", self.alice, "--output", self.output,
            passphrase=passphrase,
        )
        self.assertTrue(select.select([receiver.stdout], [], [], TIMEOUT)[0], "no invitation")
        invitation = receiver.stdout.readline()
        self.assertTrue(invitation, "receiver closed before printing an invitation")
        self.invite.write_text(invitation)
        return receiver

    def exported(self):
        destination = self.root / "exported.bin"
        self.run_command("bob", "export", "--input", self.output, "--output", destination,
                         passphrase=PASSPHRASE)
        return destination

    def header_end(self, checkpoint):
        with checkpoint.open("rb") as stream:
            self.assertEqual(stream.read(8), b"SZW-RX1\n")
            return 12 + int.from_bytes(stream.read(4), "big")

    def checkpoint_offset(self, checkpoint):
        return (checkpoint.stat().st_size - self.header_end(checkpoint)) // RECORD_SIZE * CHUNK_SIZE

    def send_args(self):
        return ("send", "--to", self.bob, "--invite", self.invite, "--input", self.input)

    def prepare_checkpoint(self, *, encrypted=False):
        block = os.urandom(1024 * 1024)
        with self.input.open("wb") as contents:
            for _ in range(48 if encrypted else 96):
                contents.write(block)

        job = self.queue_input() if encrypted else None
        receiver = self.receiver()
        if job:
            sender = self.start("alice", *self.retry_args(job), passphrase=PASSPHRASE)
        else:
            sender = self.start("alice", *self.send_args())
        deadline = time.monotonic() + TIMEOUT
        while time.monotonic() < deadline and sender.poll() is None:
            for checkpoint in self.root.glob(".syzweft-*.part"):
                if self.checkpoint_offset(checkpoint) >= 8 * 1024 * 1024:
                    self.stop(receiver)
                    self.stop(sender)
                    self.assertFalse(self.output.exists())
                    self.assertLess(self.checkpoint_offset(checkpoint), self.input.stat().st_size)
                    return checkpoint, job
            time.sleep(0.003)
        self.fail("transfer did not produce a partial checkpoint")

    def finish(self, job=None):
        receiver = self.receiver()
        if job:
            sender = self.run_command("alice", *self.retry_args(job), passphrase=PASSPHRASE)
        else:
            sender = self.run_command("alice", *self.send_args())
        _, error = receiver.communicate(timeout=TIMEOUT)
        self.assertEqual(receiver.returncode, 0, error)
        self.assertIn("Peer key exchange: X25519MLKEM768.", sender.stderr)
        self.assertIn("Peer key exchange: X25519MLKEM768.", error)
        self.assertEqual(checksum(self.exported()), checksum(self.input))
        self.assertFalse(list(self.root.glob(".syzweft-*.part")))
        return sender.stderr

    def test_resumes_after_both_processes_restart(self):
        checkpoint, _ = self.prepare_checkpoint()
        saved = self.checkpoint_offset(checkpoint)
        before = checksum(checkpoint)

        receiver = self.receiver(passphrase="wrong receiver phrase")
        self.run_command("alice", *self.send_args(), check=False)
        _, error = receiver.communicate(timeout=TIMEOUT)
        self.assertIn("unlock sealed file", error)
        self.assertEqual(checksum(checkpoint), before)
        self.assertFalse(self.output.exists())

        result = self.finish()
        self.assertIn(f"{saved} reused", result)
        self.assertIn(f"{self.input.stat().st_size - saved} sent", result)
        print(f"Verified resume reused {saved:,} bytes.")

    def test_encrypted_snapshot_resumes_a_verified_checkpoint(self):
        checkpoint, job = self.prepare_checkpoint(encrypted=True)
        saved = self.checkpoint_offset(checkpoint)
        result = self.finish(job)
        self.assertIn(f"{saved} reused", result)
        self.assertIn(f"{self.input.stat().st_size - saved} sent", result)

    def test_corrupted_checkpoint_keeps_only_authenticated_prefix(self):
        checkpoint, job = self.prepare_checkpoint(encrypted=True)
        second_record = self.header_end(checkpoint) + RECORD_SIZE
        with checkpoint.open("r+b") as contents:
            contents.seek(second_record)
            original = contents.read(1)[0]
            contents.seek(second_record)
            contents.write(bytes([original ^ 1]))
        result = self.finish(job)
        self.assertIn(f"{CHUNK_SIZE} reused", result)
        self.assertIn(f"{self.input.stat().st_size - CHUNK_SIZE} sent", result)

    def test_sealed_output_needs_explicit_verified_export(self):
        data = b"known marker must not appear in sealed ciphertext" * 1024
        self.input.write_bytes(data)
        receiver = self.receiver()
        self.run_command("alice", *self.send_args())
        _, error = receiver.communicate(timeout=TIMEOUT)
        self.assertEqual(receiver.returncode, 0, error)
        sealed = self.output.read_bytes()
        self.assertTrue(sealed.startswith(b"SZW-RX1\n"))
        self.assertNotIn(data[:48], sealed)

        destination = self.root / "invalid-export.bin"
        wrong = self.run_command("bob", "export", "--input", self.output, "--output", destination,
                                 passphrase="wrong phrase", check=False)
        self.assertNotEqual(wrong.returncode, 0)
        self.assertIn("unlock sealed file", wrong.stderr)
        self.assertFalse(destination.exists())
        self.assertEqual(self.exported().read_bytes(), data)

        self.output.write_bytes(sealed[:-1] + bytes([sealed[-1] ^ 1]))
        corrupted = self.run_command(
            "bob", "export", "--input", self.output, "--output", destination,
            passphrase=PASSPHRASE, check=False,
        )
        self.assertNotEqual(corrupted.returncode, 0)
        self.assertIn("failed authentication", corrupted.stderr)
        self.assertFalse(destination.exists())

    def test_existing_destination_is_preserved(self):
        self.output.write_bytes(b"previous content")
        result = self.run_command(
            "bob", "receive", "--from", self.alice, "--output", self.output, check=False
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("output already exists", result.stderr)
        self.assertEqual(self.output.read_bytes(), b"previous content")

    def test_rejects_unapproved_devices(self):
        self.input.write_bytes(b"approved payload")
        outsider = self.run_command("outsider", "id").stdout.strip()
        receiver = self.receiver()
        wrong_receiver = self.run_command(
            "alice", "send", "--to", outsider, "--invite", self.invite,
            "--input", self.input, check=False
        )
        self.assertNotEqual(wrong_receiver.returncode, 0)
        self.assertIn("approved receiver", wrong_receiver.stderr)
        wrong_sender = self.run_command("outsider", *self.send_args(), check=False)
        self.assertNotEqual(wrong_sender.returncode, 0)
        self.assertFalse(self.output.exists())
        self.run_command("alice", *self.send_args())
        _, error = receiver.communicate(timeout=TIMEOUT)
        self.assertEqual(receiver.returncode, 0, error)
        self.assertEqual(self.exported().read_bytes(), b"approved payload")

    def retry_args(self, job):
        return ("retry", "--job", job, "--invite", self.invite)

    def queue_input(self):
        result = self.run_command("alice", "queue", "--to", self.bob, "--input", self.input,
                                  passphrase=PASSPHRASE)
        return result.stdout.strip()

    def queue_file(self, contents):
        self.input.write_bytes(contents)
        return self.queue_input()

    def test_queued_snapshot_survives_restart_and_missing_original(self):
        contents = b"this copy stays in the outbox"
        job = self.queue_file(contents)
        self.input.unlink()
        job_directory = self.root / "alice" / "outbox" / job
        self.assertIn(f"{job}\tpending\t", self.run_command("alice", "outbox").stdout)

        snapshot = (job_directory / "payload").read_bytes()
        self.assertTrue(snapshot.startswith(b"age-encryption.org/v1\n"))
        self.assertNotIn(contents, snapshot)
        record = json.loads((job_directory / "entry.json").read_text())
        self.assertEqual(set(record), {"to", "delivered", "format"})

        receiver = self.receiver()
        wrong = self.run_command(
            "alice", *self.retry_args(job), passphrase="wrong passphrase", check=False
        )
        self.assertNotEqual(wrong.returncode, 0)
        self.assertIn("unlock outbox snapshot", wrong.stderr)
        self.assertIn(f"{job}\tpending\t", self.run_command("alice", "outbox").stdout)
        self.assertFalse(self.output.exists())
        self.run_command("alice", *self.retry_args(job), passphrase=PASSPHRASE)
        _, error = receiver.communicate(timeout=TIMEOUT)
        self.assertEqual(receiver.returncode, 0, error)
        self.assertEqual(self.exported().read_bytes(), contents)
        self.assertIn(f"{job}\tdelivered\t", self.run_command("alice", "outbox").stdout)
        self.assertFalse((job_directory / "payload").exists())

        duplicate = self.run_command(
            "alice", "retry", "--job", job, "--invite", self.invite, check=False
        )
        self.assertNotEqual(duplicate.returncode, 0)
        self.assertIn("already delivered", duplicate.stderr)

    def test_failed_retry_keeps_pending_job_and_approved_recipient(self):
        job = self.queue_file(b"only for Bob")
        outsider = self.run_command("outsider", "id").stdout.strip()
        self.receiver()
        invitation = json.loads(self.invite.read_text())
        invitation["id"] = outsider
        self.invite.write_text(json.dumps(invitation))

        result = self.run_command(
            "alice", "retry", "--job", job, "--invite", self.invite, check=False
        )
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("approved receiver", result.stderr)
        self.assertIn(f"{job}\tpending\t", self.run_command("alice", "outbox").stdout)
        self.assertFalse(self.output.exists())

    def test_outbox_rejects_busy_job_and_modified_payload(self):
        job = self.queue_file(b"original content")
        job_directory = self.root / "alice" / "outbox" / job
        self.receiver()
        args = ("retry", "--job", job, "--invite", self.invite)
        with (job_directory / "lock").open("r+b") as guard:
            fcntl.flock(guard, fcntl.LOCK_EX | fcntl.LOCK_NB)
            busy = self.run_command("alice", *args, check=False)
            self.assertNotEqual(busy.returncode, 0)
            self.assertIn("already in use", busy.stderr)

        with (job_directory / "payload").open("r+b") as payload:
            payload.seek(-1, os.SEEK_END)
            original = payload.read(1)[0]
            payload.seek(-1, os.SEEK_END)
            payload.write(bytes([original ^ 1]))
        corrupted = self.run_command("alice", *args, passphrase=PASSPHRASE, check=False)
        self.assertNotEqual(corrupted.returncode, 0)
        self.assertIn(f"{job}\tpending\t", self.run_command("alice", "outbox").stdout)
        self.assertFalse(self.output.exists())

    def test_relay_invitation_needs_matching_explicit_url(self):
        job = self.queue_file(b"still local")
        self.invite.write_text(json.dumps({
            "id": self.bob,
            "addrs": [{"Relay": "https://example.invalid/"}],
        }))
        args = ("retry", "--job", job, "--invite", self.invite)

        direct_only = self.run_command("alice", *args, check=False)
        self.assertNotEqual(direct_only.returncode, 0)
        self.assertIn("set --relay-url", direct_only.stderr)

        unknown_relay = self.run_command(
            "alice", *args, "--relay-url", "https://other.invalid/", check=False
        )
        self.assertNotEqual(unknown_relay.returncode, 0)
        self.assertIn("different relay from the configured", unknown_relay.stderr)
        insecure_relay = self.run_command(
            "alice", *args, "--relay-url", "http://example.invalid/", check=False
        )
        self.assertNotEqual(insecure_relay.returncode, 0)
        self.assertIn("relay URL must be HTTPS", insecure_relay.stderr)
        self.assertIn(f"{job}\tpending\t", self.run_command("alice", "outbox").stdout)

    def test_explicit_relay_connects_to_the_configured_host(self):
        job = self.queue_file(b"local relay connection probe")
        with socket.socket(socket.AF_INET) as relay:
            relay.bind(("127.0.0.1", 0))
            relay.listen()
            relay.settimeout(10)
            url = f"https://127.0.0.1:{relay.getsockname()[1]}/"
            self.invite.write_text(json.dumps({"id": self.bob, "addrs": [{"Relay": url}]}))
            sender = self.start("alice", "retry", "--job", job, "--invite", self.invite,
                                "--relay-url", url, passphrase=PASSPHRASE)
            connection, _ = relay.accept()
            with connection:
                connection.settimeout(10)
                self.assertEqual(connection.recv(1), b"\x16")  # A TLS handshake record.
            self.stop(sender)
        self.assertIn(f"{job}\tpending\t", self.run_command("alice", "outbox").stdout)


    def test_legacy_plaintext_job_remains_deliverable(self):
        job = "job-0123456789abcdef"
        directory = self.root / "alice" / "outbox" / job
        directory.mkdir(parents=True)
        data = b"existing queue from v0.6"
        (directory / "payload").write_bytes(data)
        (directory / "lock").touch()
        (directory / "entry.json").write_text(json.dumps({
            "to": self.bob, "delivered": False, "name": "legacy.txt",
            "length": len(data), "hash": list(hashlib.sha256(data).digest()),
        }))
        self.assertIn("legacy plaintext", self.run_command("alice", "outbox").stdout)
        receiver = self.receiver()
        self.run_command("alice", *self.retry_args(job))
        _, error = receiver.communicate(timeout=TIMEOUT)
        self.assertEqual(receiver.returncode, 0, error)
        self.assertEqual(self.exported().read_bytes(), data)


    def test_device_key_is_encrypted_and_requires_correct_passphrase(self):
        key = self.root / "alice" / "device.key"
        encrypted = key.read_bytes()
        self.assertTrue(encrypted.startswith(b"age-encryption.org/v1\n"))
        self.assertNotEqual(len(encrypted), 32)
        wrong = self.run_command("alice", "id", device_phrase="wrong key passphrase", check=False)
        self.assertNotEqual(wrong.returncode, 0)
        self.assertIn("unlock device key", wrong.stderr)
        self.assertEqual(key.read_bytes(), encrypted)
        self.assertEqual(self.run_command("alice", "id").stdout.strip(), self.alice)

    def test_legacy_device_key_requires_explicit_protection(self):
        # RFC 8032 test vector 1 for the seed and Ed25519 public key.
        seed = bytes.fromhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        public_id = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        folder = self.root / "legacy"
        folder.mkdir()
        key = folder / "device.key"
        key.write_bytes(seed)

        before = self.run_command("legacy", "id", check=False)
        self.assertNotEqual(before.returncode, 0)
        self.assertIn("run protect-key", before.stderr)
        self.assertEqual(key.read_bytes(), seed)

        migration = self.run_command("legacy", "protect-key")
        self.assertIn(public_id, migration.stdout)
        self.assertNotIn(seed, key.read_bytes())
        self.assertEqual(self.run_command("legacy", "id").stdout.strip(), public_id)
        self.assertNotEqual(self.run_command("legacy", "protect-key", check=False).returncode, 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
