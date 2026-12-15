"""Regression tests for transcript binding and approval verification."""

import base64
from pathlib import Path
import secrets
import tempfile
import time
import unittest

from link import APPROVE, LAYOUT, MAGIC, decode_request, sha256, verify_approval
from probe import run


class LinkingTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.directory = Path(folder.name)
        self.phone = self.generate("phone")
        self.laptop = self.generate("laptop")
        self.transport = secrets.token_bytes(32)
        self.nonce = secrets.token_bytes(32)

    def generate(self, name):
        key = self.directory / f"{name}.pem"
        public = self.directory / f"{name}.der"
        run("openssl", "genpkey", "-algorithm", "EC", "-pkeyopt", "ec_paramgen_curve:P-256",
            "-out", str(key))
        run("openssl", "pkey", "-in", str(key), "-pubout", "-outform", "DER", "-out", str(public))
        return public.read_bytes()

    def sign(self, name, message):
        source = self.directory / "input"
        signature = self.directory / "signature"
        source.write_bytes(message)
        run("openssl", "dgst", "-sha256", "-sign", str(self.directory / f"{name}.pem"),
            "-out", str(signature), str(source))
        return signature.read_bytes()

    def request(self, expiry):
        signed = LAYOUT.pack(MAGIC, expiry, self.nonce, self.transport, sha256(self.phone),
                             len(self.laptop)) + self.laptop
        return base64.b64encode(signed + self.sign("laptop", signed))

    def test_requires_the_pinned_phone_and_the_exact_request(self):
        token = self.request(int(time.time()) + 60)
        digest, transport, key = decode_request(token, self.phone)
        self.assertEqual(transport, self.transport)
        self.assertEqual(key, self.laptop)
        record = {
            "request_sha256": digest.hex(),
            "signature": base64.b64encode(self.sign("phone", APPROVE + digest)).decode(),
        }
        verify_approval(digest, self.phone, record)
        with self.assertRaisesRegex(ValueError, "different approving phone"):
            decode_request(token, self.laptop)
        with self.assertRaisesRegex(ValueError, "different request"):
            verify_approval(secrets.token_bytes(32), self.phone, record)
        with self.assertRaises(RuntimeError):
            verify_approval(digest, self.laptop, record)

    def test_rejects_expired_request_and_altered_transport_id(self):
        with self.assertRaisesRegex(ValueError, "expired"):
            decode_request(self.request(int(time.time()) - 1), self.phone)
        request = bytearray(base64.b64decode(self.request(int(time.time()) + 60)))
        request[48] ^= 1  # First byte of the transport ID.
        with self.assertRaises(RuntimeError):
            decode_request(base64.b64encode(request), self.phone)


if __name__ == "__main__":
    unittest.main(verbosity=2)
