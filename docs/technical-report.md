# Syzweft technical report

**v0.30 Android and Linux preview · December 14, 2026**

Syzweft is a device-first messenger. Devices hold the history and pending
deliveries. Direct QUIC is preferred, and an Iroh-compatible relay can forward
live encrypted traffic if the direct path is unavailable.

## Current implementation

| Area | Implementation |
| --- | --- |
| Clients | Android uses native screens, an embedded WebView for call media, and JNI into Rust. Linux uses a Rust service bound to IPv4 loopback and a browser-based interface with a per-process API token. |
| Identity and pairing | A passphrase-encrypted Iroh device key identifies each endpoint. Single-use links and QR codes share an invitation. Contact acceptance uses the authenticated peer ID. |
| Chat and groups | `syzweft/chat/1` carries text, attachment offers, group roster changes, and call signaling. DM and group delivery receipts record that a peer saved an item. Group delivery is tracked per recipient. |
| Storage | The local history uses XChaCha20-Poly1305 with a key derived from the device secret. Pending messages remain in that history. Chat attachments have encrypted outgoing snapshots and an encrypted local receiving cache. |
| Message changes | Authors can edit their text or publish a deletion tombstone. A peer can set one reaction per message. Edits and reactions use per-message or per-actor revisions, respectively. Authenticated updates retry from the local, encrypted outbox, with group delivery scoped to the original audience and current members. Deleted content is excluded from local search results. |
| Inbox state | Unread cursors and mute settings are local to the encrypted history. The receiver counts each message in the same save as delivery and acknowledges locally only the history displayed by the UI. Muting suppresses message and file alerts while delivery and call alerts continue. |
| Chat activity | Separate local switches for typing and read receipts default off. Typing frames carry no draft text, use authenticated peer connections, and expire in memory after five seconds. The foreground chat read cursor queues batches of message IDs for their original authors in encrypted local history. Group receipts require current roster membership and original message audience. Turning receipts off clears pending batches while preserving the local unread cursor. |
| Replies and search | Replies carry an author and message ID. Each receiver renders the quote from history it already has. Search scans the selected conversation locally and returns positions for navigating older history. |
| Calls | Calls use WebRTC. The built-in, per-call loopback TURN gateway can relay live WebRTC packets through Syzweft's authenticated peer connections. A user does not configure a separate TURN server. Groups currently support up to six callers. |
| Phone migration | `syzweft/chat-move/1` uses an ephemeral receiver and a high-entropy QR capability. The receiver privately stages and checks the transferred identity, history, and network preferences. The source retires its chat identity before authorizing atomic publication at the destination. |
| Standalone transfers | `syzweft/transfer/2` and the hardware-approved variants use verified prefix resumption. The receiver checks the final SHA-256 before sending its save receipt. |

## Delivery, network, and trust boundaries

- The app requires the actual negotiated `X25519MLKEM768` group on Syzweft peer
  connections. This is a hybrid key-exchange policy. WebRTC media has its own
  security session, and group chats are delivered over authenticated peer
  connections rather than a separate group key-ratchet protocol.
- Default app networking can use Iroh's shared HTTPS relay. Both ends can
  select a compatible relay or choose direct-only mode. The relay can observe
  endpoint metadata, timing, and volume. The app uses no relay-hosted message
  queue. Delivery waits until sender and recipient are reachable.
- Android keeps an ongoing receiving service while Messages is unlocked.
  Android permission, process and battery policy still apply. After reboot or
  force-stop, the user opens and unlocks the app again. Active calls should
  remain on the call screen in this preview.
- Hardware-backed P-256 proofs apply to the standalone file workflows that
  explicitly require them. They are separate from the passphrase-encrypted
  transport identity used for chat and migration.
- Migration requires a fresh destination and the existing passphrase. The old
  encrypted data remains on disk, and the old installation stops opening its
  moved chat identity. This moves an identity between phones. Loss of every
  copy of that identity or its passphrase remains a recovery limitation.

## What was verified

The current release uses the repository's Rust tests and browser smoke checks.
These cover pairing, offline retry and restart, group delivery and removal,
encrypted attachments, reply history boundaries, local search, and transactional
migration. Chat activity tests cover typing expiry, opt-in, local receipt retry
after restart, disabling receipts with pending work, and group reader counts. Live tests exercise chat and file forwarding, media tunneling, and
phone-migration transport over the shared relay. Browser media tests exercised
relay-only DM audio/video and three-participant video. The Android build is a
signed ARM64 debug preview. Those checks do not replace current physical-phone
background, call, and two-phone migration validation.

The historical physical-device results below identify the version and setup of
each measurement. The project has no independent security audit or controlled
comparison demonstrating superiority to other messengers.

## Standalone file protocol and verified resumption

1. **Verify the device IDs.** Alice and Bob exchange their full public IDs in person or over a trusted channel. A network address helps locate a device. The key proves who is there.
2. **Start receiving.** Bob enters Alice’s approved ID, chooses where to save the file, and shares his invitation. Alice checks the invitation against Bob’s independently verified ID before connecting.
3. **Agree on where to resume.** Iroh authenticates the connection and Bob checks Alice's approved ID. Alice sends the full length and SHA-256 fingerprint. Bob looks for a checkpoint for that sender, file and destination and offers its byte count and fingerprint. If Alice gets the same fingerprint by hashing the same number of source bytes, Alice sends from that point. If the fingerprints differ, Alice starts again at zero.
4. **Verify and finish.** Bob checks the SHA-256 of the full file, including any reused bytes, against Alice's original fingerprint. Bob flushes and syncs the file and publishes it under the final name without overwriting an existing file. Alice reports delivery after receiving Bob's acknowledgment.

Think of the fingerprint as a short summary of the bytes already saved. If the receiver has the first 20 MiB, the sender checks a summary of its own first 20 MiB. When they match, the receiver can ask for byte 20 MiB onward.

The wire protocol identifies itself as `syzweft/transfer/2` during the QUIC handshake. One bidirectional stream carries both directions. The sender sends an unsigned 64-bit big-endian length and a 32-byte SHA-256 digest. The receiver replies with the same field layout for its partial file. The sender replies with an 8-byte selected offset and streams the remaining bytes, then finishes. The receiver writes the single byte `0x01` after saving and finishes its side of the stream. The file format on the wire is unchanged since v0.2. The v0.6 peer security gate requires a compatible hybrid handshake, so classical-only versions cannot exchange files with it. Relay mode still requires an explicit URL on both devices. No filename travels on the wire.

A checkpoint is a hidden .syzweft-*.szw.part file next to the output. Its name is derived from the approved sender's key and the chosen destination name. The announced digest is kept inside the protected header. The receiver uses the same passphrase on every retry for that file. Linux and Android publish the completed encrypted file with a no-overwrite atomic rename. Other targets publish with a hard link and remove the checkpoint name. If the receiver saves successfully and the connection drops before the sender receives the receipt, the sender may see a failure even though the receiver has the file.

## Standalone file outbox

Think of it as putting a copy of an outgoing letter by your door. Syzweft holds it on your device until you choose to send it, and your recipient can open their copy later.

1. **Queue.** `queue --to BOB_ID --input photo.jpg` asks for a passphrase, encrypts a copy into the local state folder, and includes the file's SHA-256 in that encrypted copy. It creates no network connection. Wait for the job ID before moving or deleting the original file.
2. **Retry.** `outbox` shows pending and delivered jobs. Once Bob is reachable, `retry --job JOB_ID --invite invite.json` unlocks the queued copy using the same passphrase. It matches Bob's invitation to the recorded device ID and checks the recipient recorded inside the encrypted snapshot. The regular resumable transfer sends the bytes Bob still needs, and Bob compares the assembled file with the original SHA-256.
3. **Record delivery.** After Bob verifies, saves, and acknowledges the file, Syzweft atomically updates the local job to delivered and removes its queued copy. The small delivery record stays on the device. An exclusive job lock prevents two retries for the same job from running at the same time.

A pending entry is not a promise of automatic delivery. A failed connection keeps the job pending, and a lost acknowledgment can leave it pending even if Bob saved the file. Confirm with Bob before treating that last case as undelivered. The encrypted queued copy uses local disk space. A wrong passphrase leaves the copy pending. It contains no remote storage or notification setup. A copy interrupted while still being queued is not available for retry until Syzweft has recorded a complete job.


## Historical verification, v0.1–v0.12

The Rust build succeeded on Fedora. The earlier v0.1 verification below used separate processes on the same laptop.

| Check | Observed result |
| --- | --- |
| Restart and identity | A restarted device kept the same public ID. Separate state directories produced different IDs. The generated private-key file had Linux mode `0600`, meaning only its owner had read and write permission. |
| Sender and receiver verification | The sender rejected an invitation with a mismatched receiving ID. The receiver rejected a third device, then accepted the approved sender. |
| Small payloads | A UTF-8 text message and an empty file both arrived byte-for-byte. |
| Large payload | A 2,050 MiB file arrived with the same SHA-256 digest as the source. The debug build took about 105 seconds on the same host. This measures one local run. |
| Output and interrupted transfer | An existing destination stayed intact. When the input was truncated mid-send, both sides reported failure and no final or temporary output remained after cleanup. |

### What changed in v0.2

The current Linux regression suite covers a transfer interrupted by killing both processes, a damaged checkpoint, an existing destination, and unapproved peers. In the final run, the restarted transfer reused 8,425,472 bytes of a 96 MiB file. It sent only the remainder and the completed file matched the source SHA-256. The damaged checkpoint must trigger a full resend. I also verified an authenticated transfer between two isolated IPv4 subnets on Fedora, connected through a software router.

Run the automated checks with `cargo build --locked` and `python3 tests/resume.py`. Checkpoint revalidation reads the saved prefix on both sides. That trades local disk work for less traffic on the network.

The initial v0.2 check used Linux network namespaces on one laptop while ADB had no connected phone. Fedora exposed a TPM device during v0.1, but the session lacked permission to open it. Hardware-backed signing and linking were tested in later milestones below.

### Physical Android test

I built the same Rust source for ARM64 Android (`aarch64-linux-android`) with the Android NDK and API 28 as the native build target. The laptop compiles machine code for the phone's processor, then ADB copies and launches the terminal executable on the vivo I2212 (Android API 36). USB carried the executable, invitations, and test controls. Syzweft's file payloads traveled over direct authenticated QUIC on the shared Wi-Fi network. [Rust Android target support](https://doc.rust-lang.org/rustc/platform-support/android.html) · [Android NDK cross-compilation](https://developer.android.com/ndk/guides/other_build_systems)

| Check | Observed result |
| --- | --- |
| Launch and identity | The phone ran Syzweft 0.2.0 and returned the same device ID across repeat invocations. It differed from the laptop's ID. |
| Fedora to phone | A sample text arrived with the same SHA-256 on both devices. |
| Phone to Fedora | The phone sent the text back, and the result matched the original bytes. |
| Resume on the phone | I interrupted a 48 MiB transfer and restarted both processes. The phone reused 5,229,622 bytes, and the completed file matched the source SHA-256. |

The first on-device run exposed a permission failure when saving via a hard link in the ADB shell directory. The Linux and Android code now publishes the verified file with an atomic rename that refuses to replace an existing destination. A regression test confirms that an existing output and the pending checkpoint both survive that conflict.

In shell mode, the network library briefly logs that the Android app context is missing, catches that condition, and continues. The test used ADB to launch the terminal prototype. It did not exercise an installable Android UI, locked-screen delivery, cellular or cross-internet links, or hardware-backed keys.

### Outbox verification in v0.3

The Fedora suite passed seven CLI checks and one Rust unit test. New checks cover sending after the original file has been removed, preserving a failed job with its original recipient, rejecting changed queued bytes, keeping two retries from running together, and refusing to retry a job already recorded as delivered.

I also stopped a v0.2 receiver after it issued an invitation. The v0.3 sender timed out and kept the job pending. After restarting the receiver with a fresh invitation, it delivered the same job to v0.2 and recorded the receipt.

On the vivo I2212, I queued a sample file before Fedora started listening, removed the original test file on Android, and then delivered the queued copy over Wi-Fi. Fedora received identical bytes. A new Android process showed the job as delivered, and the queued payload file was reclaimed. A separate 48 MiB phone transfer resumed from a checkpoint of 5,983,189 bytes and matched its source SHA-256.

These tests exercised the command-line builds. The outbox has no background sender. The next test connects the same devices over independent internet connections.

### Internet test on separate networks

I kept Wi-Fi off on the vivo I2212 and verified that its default routes used mobile data. The Fedora laptop used a separate Wi-Fi connection and a different public IPv6 prefix. The phone was connected by USB for ADB commands and invitations. Syzweft carried the payloads directly over public IPv6 with relays disabled.

| Check | Observed result |
| --- | --- |
| Text both ways | Fedora sent sample text to the phone, and the Android outbox sent it back to Fedora. Both payloads matched the original. |
| Standard invitations | Both directions also worked using the invitations the program generated, with no address edits. |
| Interrupted file transfer | A 12 MiB file resumed after both transfer processes restarted. Syzweft reused 2,646,963 bytes, sent the remaining 9,935,949 bytes, and the final SHA-256 matched the source. The test used only public IPv6 addresses in the invitations to verify the network path. |

The result verifies a public IPv6 path for these two connections. A larger sample was stopped deliberately and replaced with a 12 MiB sample to limit mobile data usage. I removed the temporary Android test files afterward.

### IPv4 and what happens when the direct path fails

I kept the phone on mobile data and the laptop on separate Wi-Fi. Both were running Syzweft 0.3 with relays disabled. For the failure test I restricted the invitations to their IPv4 addresses. The laptop advertised an address in the private-use range, and the phone advertised one in the IPv4 Service Continuity range. Neither range is globally reachable. This build exchanges device addresses through invitations and does not discover a public NAT mapping. [IANA IPv4 special-purpose registry](https://www.iana.org/assignments/iana-ipv4-special-registry)

| Check | Observed result |
| --- | --- |
| Direct IPv4 over mobile data and Wi-Fi | Both directions timed out. The configured connection deadline was 15 seconds, and the CLI attempts finished after about 18 seconds including setup and teardown. |
| Local state after timeout | Both jobs stayed pending. Each sender retained the original queued bytes, and neither receiver published an output file. |
| Recovery when a direct path returned | I retried the same jobs using fresh public IPv6 invitations. Both arrived byte for byte and were marked delivered. |
| IPv4 with a reachable route | A separate IPv4-only test across two subnets routed on Fedora delivered and verified its sample file. |

Syzweft can transfer over IPv4 when the devices have a reachable route. On the tested internet connections, the addresses in the IPv4-only invitations could not establish that route, so the app left the payloads in the local outboxes. Network settings stayed unchanged during the tests.

### Optional encrypted relay in v0.4

A relay is a forwarding point. When both devices opt in with `--relay`, Syzweft can establish its authenticated connection through one of Iroh's shared public relays. The relay receives encrypted packets and forwards them to the other device. The devices still verify each other's keys before transferring, and the recipient still verifies the file hash and sends a receipt. The relay operator can observe endpoint IDs, connection addresses, timing, and traffic volume. The public service is free to use, with rate limits and no uptime guarantee. [Iroh public relay service](https://www.iroh.computer/)

Without the flag, Syzweft binds without a relay and refuses relay-bearing invitations. With the flag, the receiver waits briefly for a public relay before advertising it, and the sender accepts relay addresses only from Iroh's built-in public relay list. The peer's identity still comes from the manually shared invitation and the separately approved key. Iroh can start on a relay and move to a direct route. The terminal reports the selected route when the transfer completes.

The live relay requires both devices to be connected. It forwards packets while they are in transit. The outbox still holds files locally when a recipient cannot be reached, and a retry uses the same job. The save timer starts after the QUIC transport acknowledges the finished stream, unless the application receipt arrives first.

#### Phone and laptop verification

I used the same vivo I2212 on cellular and Fedora on separate Wi-Fi. Each retry was authenticated by the approved device ID. No relay infrastructure or paid service was set up.

| Check | Observed result |
| --- | --- |
| Direct-only IPv4 | The connection timed out in about 18 seconds including process setup and shutdown. The job stayed pending. |
| Explicit consent | The direct-only sender rejected the relay-bearing invitation before connecting. Linux regression tests also verified rejection of relay URLs outside the public allowlist. |
| Fedora to Android | Retrying the same job with `--relay` on both devices sent 512 KiB through the public relay. The phone verified the original SHA-256 and Fedora recorded the receipt. |
| Android to Fedora | The reverse 512 KiB transfer also used an encrypted relay and matched the original SHA-256. |

I isolated the Fedora relay test in an IPv4-only network namespace that blocked peer UDP and allowed DNS. The invitations advertised IPv4 and public relay addresses, and both peers reported a relay path at completion. The laptop's ordinary network settings were outside the test namespace. An earlier 512 KiB attempt exposed a receipt deadline that started while data was still buffered. After moving the deadline to the transport acknowledgment, both 512 KiB runs completed. The Linux Rust unit test and all eight CLI regression tests passed.


### Relay policy change in v0.5

The v0.4 public relay proved that a fallback path can work. v0.5 removed the built-in public relay selection and the old `--relay` switch. Direct-only is still the default. The explicit option is `--relay-url`, which configures one Iroh-compatible HTTPS server on each device. The sender checks advertised relay addresses against its own configured URL before it opens a connection. An invitation cannot implicitly opt the sender into a service.

No Syzweft-owned relay is deployed as part of this change. Running one on existing hardware can avoid a rental bill, but the machine still needs power, Internet reachability, disk where applicable, and available bandwidth. Removing a provider's policy limit gives the operator control of the relay; it does not increase the network's physical capacity.

The Linux suite passed nine CLI regression tests and one Rust unit test. A local TCP listener observed the TLS handshake when explicitly configured as the relay. Wrong relay URLs, cleartext URLs, and relay invitations without opt-in were rejected. This checks address selection and transport initiation through the normal CLI. A complete transfer through a Syzweft-operated relay remains future work. Direct sample transfers passed both ways on the vivo and Fedora with v0.5, including delivery from the Android outbox.


### Post-quantum peer protection in v0.6

A person who records encrypted traffic today might try to unlock it years later. An ordinary handshake can leave the recorded data dependent on a public-key algorithm that a sufficiently capable quantum computer may eventually break. Syzweft v0.5 explicitly selected Iroh's classical-only build. With v0.6, each peer uses the standard hybrid `X25519MLKEM768` TLS key exchange. It combines the conventional X25519 agreement with ML-KEM-768 as part of one handshake. The session keys depend on both contributions, giving protection as long as at least one component remains secure under the construction's assumptions. [RFC 10024](https://datatracker.ietf.org/doc/html/rfc10024) · [NIST ML-KEM standard](https://csrc.nist.gov/pubs/fips/203/final) · [Iroh 1.7 release](https://www.iroh.computer/blog/iroh-1-7-0)

Both endpoints inspect the actual negotiated group before processing transfer data. The sender refuses to open a file-transfer stream if the peer used a classical-only exchange. The receiver closes that peer connection before accepting a file stream. The rule applies to the TLS session between the two devices, including when packets pass through a relay. The TLS connection to a configured relay can negotiate independently.

This change protects the key agreement for new one-to-one transfers against a passive record-now, decrypt-later attacker. Earlier classical captures remain under their original protection. Ed25519 still authenticates device identities and needs its own migration for resistance to a future attacker who can forge signatures in real time. Local files and outboxes in the prototype still need encryption at rest. Future mailboxes and group chat need their own message-encryption design. The IETF's work on hybrid MLS cipher suites is a separate track. [IETF hybrid MLS draft](https://datatracker.ietf.org/doc/draft-ietf-mls-pq-ciphersuites/)

#### Verification

The Fedora and Android builds each reported `X25519MLKEM768` on both ends of sample transfers in both directions. A separate test paired v0.6 with the v0.5 classical-only build in each direction. Both attempts were rejected, both jobs remained pending, and the receivers created no output or partial file. The automated tests also check the negotiated group on normal transfers and verify that the sender opens no file stream when a classical-only peer is used. The relay-specific TLS session was outside this verification.


### Passphrase-encrypted outbox in v0.7

The outbox is the sender's waiting area. In earlier versions, reading the device's storage could reveal a queued copy even though the network transfer was encrypted. v0.7 wraps each new queued copy with the age file-encryption format. A strong passphrase unlocks that copy. Syzweft keeps the ciphertext, while the passphrase comes from the user each time the copy needs to be opened. [Age file format](https://age-encryption.org/v1) · [Age Rust library](https://docs.rs/age/0.13.0/age/)

Age uses scrypt with a fresh salt to derive a key from the passphrase, then encrypts and authenticates the payload in chunks. Syzweft uses a scrypt work factor of `2^17` for its prototype format. Inside the encrypted stream it stores the recipient, filename, byte length, and SHA-256. The terminal can list the job's public recipient and status from a separate index. A retry opens the encrypted stream and sends through the existing hybrid-secured connection. Each chunk is checked as it is decrypted, and Syzweft writes no plaintext temporary file on the sending side. If a saved receiver checkpoint fails its comparison, the sender reopens the encrypted copy and starts over.

A lost passphrase means the queued copy cannot be unlocked. The original source remains the user's file. Existing plaintext queue entries remain readable and the outbox labels them explicitly. The following milestone extends at-rest protection to the receiver.

#### Verification

Two Rust unit tests and eleven Linux CLI tests passed. They cover an encrypted snapshot surviving removal of the original, wrong-passphrase rejection, altered ciphertext, a verified resume, a restart after a damaged receiver checkpoint, and delivery of an older plaintext queue entry. The encrypted-index test checks that the filename, logical length, and plaintext digest are absent from the visible index.

On the vivo I2212, I queued a sample file, checked that its copy had an age header, removed the temporary original, and entered a wrong passphrase. The job stayed pending and Fedora had no output file. Retrying with the correct passphrase delivered byte-for-byte matching data over the hybrid-encrypted connection and reclaimed the phone's queued copy. This test exercised the terminal prototype over ADB.

### Receiver-sealed files in v0.8

The receiver chooses a passphrase. Syzweft generates a random file key and uses age passphrase encryption to protect that key, the expected plaintext length, and the source SHA-256. Before writing a record, Syzweft encrypts and authenticates the bytes with XChaCha20-Poly1305 and a fresh 24-byte random nonce. The authentication tag also binds the record to the file length, digest, and byte position. The receiver container and its recovery rules are Syzweft's own format. They use established cryptographic components. [RustCrypto XChaCha20-Poly1305](https://docs.rs/chacha20poly1305/0.11.0/chacha20poly1305/) · [Age file format](https://age-encryption.org/v1)

A sealed file starts with an eight-byte version signature, a four-byte big-endian envelope length, and the age key envelope. Each following record contains a nonce, ciphertext, and a 16-byte authentication tag. A full record holds 128 KiB of payload, with a shorter last record when needed. The receiver verifies each existing record in order and hashes the verified prefix before offering it to the sender. If a record is damaged or cut short, it discards that record and the tail after it. A passphrase failure leaves the checkpoint intact. The completed encrypted ciphertext is published only once the decoded byte count and digest match the sender's announcement.

Use the explicit export command to recover a readable copy. It checks every record and the complete SHA-256 before publishing a new output file. Losing the receive passphrase prevents opening the sealed file or resuming its checkpoint. Software identity keys and pre-v0.8 plaintext files still need separate protection. The network transfer frames remain unchanged.

#### Verification

Two Rust unit tests and twelve Linux CLI checks passed. An interrupted transfer reused 8,388,608 verified bytes after both processes restarted. Entering the wrong passphrase left that checkpoint byte-for-byte unchanged. A separate test corrupted the second record, reused the first authenticated 128 KiB, and resent the remainder. A corrupted completed file failed to export and left no readable destination.

On the vivo and Fedora, I transferred a sample both ways, saved sealed files on both devices, and exported identical bytes. A wrong passphrase on the vivo produced no readable file. The Android test used the terminal build through ADB.

### Device identity keys in v0.9

A device key is the private signing key that lets Syzweft prove which device is connecting. New keys are stored in passphrase-encrypted age files. Syzweft unlocks the key for the current process when it shows the device ID, starts a receiver, or sends a file. Listing the outbox, queueing a file, and exporting an already received file do not need this identity key.

The explicit `protect-key` command migrates a previous 32-byte plaintext key in the same state directory. It writes an encrypted temporary file, unlocks it to verify the public ID, and atomically replaces the active key file. The device ID, invitations tied to it, and pending jobs remain associated with the same key. Plaintext backups or copies made before migration remain readable. Forgetting the device passphrase prevents unlocking the encrypted software key, so keep a secure backup.

I migrated a disposable legacy identity on the vivo I2212. The public ID matched before and after protection, a wrong device passphrase failed, and the protected identity transferred files in both directions with Fedora. Four focused CLI checks and two Rust unit tests passed.

### Hardware signing prototype

The device identity in the transfer CLI is still the encrypted software key introduced in v0.9. The new hardware signing test creates a second key specifically to verify that a device can sign with private key material held inside its security hardware. The phone or TPM gets a short purpose label and a fresh 32-byte challenge. It signs those bytes with P-256 ECDSA and SHA-256. The laptop uses the public key to check the response, then changes a byte of the challenge and confirms that the signature is rejected.

On Android, a debug instrumentation APK generates the key inside Android Keystore. It accepts the hardware security levels TEE or StrongBox and checks that the reported key origin is generated and the private key has no export encoding. The test reads the security level locally. Verifying a remote attestation certificate chain and binding this key to a Syzweft account or transport identity are future work. [Android hardware security levels](https://developer.android.com/reference/android/security/keystore/KeyInfo#getSecurityLevel()) · [Android key attestation](https://developer.android.com/privacy-and-security/security-key-attestation)

On Fedora, the test asks TPM2 for a temporary signing key under the null hierarchy. It checks that the key was generated by that TPM and marked fixed to the TPM and its parent, then verifies two signatures with OpenSSL. The test uses no persistent TPM handle and performs no hierarchy provisioning. A separate software TPM option exercises the same signing steps while reporting that its result came from a simulator. [TPM key creation](https://tpm2-tools.readthedocs.io/en/stable/man/tpm2_createprimary.1/) · [TPM signing](https://tpm2-tools.readthedocs.io/en/stable/man/tpm2_sign.1/)

| Test | Observed result |
| --- | --- |
| vivo I2212 and Fedora verifier | Android reported `TEE`. Fedora independently verified two fresh signatures from the same public key and rejected both altered challenges. |
| Fedora software TPM | The temporary key signed two fresh challenges. The verifier accepted the signatures and rejected the altered challenges. |
| Fedora physical TPM | Passed after the user granted access to `/dev/tpmrm0`. A temporary TPM key signed two fresh challenges, and the independent verifier rejected both altered challenges. |

### Phone-approved laptop linking prototype

The laptop generates a P-256 signing key inside its TPM. A wrapped copy of the private key can be stored outside the chip, and the prototype reloads it in the same TPM to sign again. The laptop signs a request containing a fresh nonce, five-minute deadline, Syzweft transport ID, the laptop hardware public key, and the fingerprint of the original phone's signing key. For this test, the verifier pins the original phone's public key over the trusted USB connection.

The phone checks the laptop signature and displays a pairing code derived from the signed request. Only tapping **Approve laptop** creates an approval. The phone signs the exact request digest using its existing hardware-backed Keystore key. Fedora checks that signature against the pinned phone public key and asks the same laptop TPM key to sign a second challenge. It then saves one approval record locally. A changed transport ID, expired request, different phone key, or approval for another request fails verification.

The pairing test exchanges request and approval files over USB. It records the approval locally for a test identity. Hardware provenance was observed on the two test devices. Remote hardware attestation, account enrollment, and individual device revocation are separate protocol steps.

Host verification tests passed for the correct pinned phone, altered transport identity, an expired request, a substituted phone key, and an approval for another request. The physical Fedora TPM created and signed the laptop request. Before tapping on the phone, Fedora found no approval and did not create a local link record.

The user approved the test request on the vivo. Fedora verified the phone's signature with the previously pinned hardware public key and verified a second challenge signed by the reloaded laptop TPM key. Fedora then saved the link record for the exact laptop transport identity. An altered phone signature and a second attempt to accept the same request were both rejected. The completed link was a prototype record for a disposable Syzweft identity.

### Hardware-approved file transfers in v0.10

Think of pairing as the phone signing a permission slip. Each time the laptop sends a file in approval-required mode, the receiver checks the slip and gives the laptop a new challenge. The laptop's TPM signs the challenge. Someone who copies the slip still needs the approved laptop key to produce that signature.

The receiver sets `--require-approval-from` and supplies the trusted phone public key in DER format. A linked Fedora laptop passes `--device-link` to `send` or `retry`. These commands use a dedicated QUIC protocol identifier. The receiver matches the phone-signed approval to the sender's authenticated Ed25519 transport ID. It then verifies a P-256 ECDSA signature from the laptop. The proof includes a random 32-byte challenge, the approval request digest, and key material exported from that specific TLS connection. This lets the receiver verify the proof only on the connection it issued the challenge for. Both checks happen before the file protocol starts.

An issued approval stays usable after the five-minute pairing window as long as its phone key is trusted. The receiver pins one approving key and has no individual device revocation list. The current sender integration uses a Fedora TPM with `tpm2-tools`. Android verifies the proof in the CLI prototype. The Android app's Keystore continues to sign pairing approvals. Direct-only remains the default network mode, and the receiver must explicitly require approval.

I tested this with the actual vivo I2212 and Fedora laptop over their USB tether network, using a previously approved test identity. The phone refused an ordinary connection and an approval with a changed signature. A genuine approval paired with the wrong TPM key also failed. The same outbox job stayed pending and Android produced no finished file during those attempts. With the original TPM key, the job delivered 384 KiB and the Android export matched the sender's SHA-256.

### Phone-to-laptop hardware proof in v0.11

The laptop remembers two public values for the phone. One is the Syzweft ID it sees when the phone connects. The other is the key that checks signatures from the phone's security hardware. Before letting the file through, the laptop asks the phone to answer a fresh challenge. The phone hands the challenge to Android Keystore, which signs it while keeping the private key inside the hardware.

On Fedora, `receive --from PHONE_DEVICE_ID --require-phone-key phone.der` pins both values. The Android terminal build selects the corresponding QUIC protocol with `send --android-keystore` or `retry --android-keystore`. The receiver checks the expected transport ID and hybrid TLS group first, then verifies an ECDSA P-256 signature over a phone-specific domain, the fresh nonce, the authenticated phone transport ID, and TLS-exported material tied to the connection. The payload stream starts only after the laptop acknowledges the proof.

The Android terminal build calls the signing test APK through shell instrumentation. The APK accepts a fixed-size transfer proof and signs it under the transfer-specific domain. It uses the enrolled, non-exportable TEE or StrongBox key. The laptop's trust is based on the public key verified over USB during setup. This is a developer workflow that uses a debug APK. A distribution build will need an in-app Keystore bridge.

On the physical vivo I2212, Android reported a TEE key. Its public key matched the one already pinned from laptop pairing. Over the direct USB tether network, Fedora rejected the same phone transport ID in ordinary mode and rejected a signature checked against an unrelated P-256 key. Both attempts left the encrypted outbox job pending. With the enrolled phone key, a queued retry and an immediate send each delivered the 512 KiB test file. Fedora exported identical bytes and the SHA-256 matched. The reverse compatibility test also delivered a file from Fedora v0.11 to Android v0.10 using the existing phone-approved laptop TPM key.

### Android file picker and in-app signing in v0.12

Open Syzweft, tell it which laptop to send to, and choose a file through Android's file picker. Android gives Syzweft permission to read the selected file. When the laptop asks for proof, Syzweft asks the same hardware-backed phone key to sign the challenge. The app reports delivery once the laptop confirms the save.

The Java activity uses Android's Storage Access Framework to pick a file or invitation and export the phone public key. It passes a selected file descriptor to the Rust library over JNI. A regular file is read directly by the transfer code. If the provider returns a pipe, the app buffers it into an unlinked private temporary file so Rust can rewind it for hashing and verified resumption. The app's separate transport identity is encrypted with the user's device passphrase in app-private storage.

The app and CLI share the Rust invitation checks, hybrid TLS policy, connection-bound proof, and verified file transfer code. The app invokes Android Keystore in its own process using JNI. Sending from the app uses no ADB command or signing instrumentation and uses direct QUIC. The developer APK keeps its existing package name and signing certificate for in-place upgrades, which preserves access to the enrolled hardware key. The Android screen is a one-file sender. Fedora still receives using the terminal command.

On the vivo I2212, an integration test called the installed app's native sending entry point with an open file descriptor. The app used the same phone public key pinned during earlier pairing. Fedora verified the hardware proof, saved a 384 KiB file over the direct USB tether network, and exported bytes matching the source SHA-256.

After the phone was unlocked, the interactive test opened the laptop invitation in Android's document picker, selected a 512 KiB test file from Downloads, and tapped **Send file**. The phone displayed the laptop's save confirmation. Fedora verified the fresh signature against the previously pinned phone key, negotiated `X25519MLKEM768`, and saved the file over the direct USB tether connection. The exported bytes matched the test file. Their SHA-256 was `8f8382a45340c2526e52560586b09b8b06b4f99267103f7474281f38552cd42f`. ADB staged the test documents and drove the taps. Syzweft transmitted the file over QUIC from inside the app.
