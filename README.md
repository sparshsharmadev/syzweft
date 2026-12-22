# Syzweft

Syzweft is an open-source messenger for Android and Linux. Chat history
lives on your devices. The hosted account service can temporarily queue
encrypted one-to-one texts, photos, videos and files when the recipient is offline.

## Desktop and Android development preview

The current source uses the original Syzweft artwork, bundled Inter,
pure black backgrounds and blue accents. Sending a file or completing its first download
keeps an encrypted original in the app’s private storage. Hosted accounts can upload encrypted copies from Android or Linux for later collection. When hosting
is unavailable, updated clients automatically receive direct transfers up to
512 MiB. [See offline delivery and linked devices](docs/account-backups.md#receiving-files-after-the-sender-goes-offline). Recent thumbnails are cached separately on disk
(up to 256 encrypted JPEGs, 192 KiB each). They can be rebuilt locally and
are excluded from chat backups. After the first transfer, video playback
and seeking work offline on both clients. The player reads authenticated
ranges from the encrypted original, including after a restart. The first
open unlocks the file key. Locking clears decrypted previews and closes
the readers. Saving a separate copy still processes the entire file.
The default [account service](docs/account-backups.md) recovers your identity and the last uploaded encrypted profile. Export an encrypted backup for chats and files before removing app data.
Before uninstalling on Android, [save an encrypted chat backup](docs/android-backups.md).
For the separate Android preview, build with `SYZWEFT_SIDE_BY_SIDE=1` and the same output
directory as your previous preview. It uses `dev.syzweft.preview`, with
separate storage from `dev.syzweft.signingtest`. Android keeps the existing package
and test key for compatible upgrades. Use the original build directory or
supply its test-apk.jks to retain the signature. Never distribute that key.

See [desktop setup](packaging/Desktop.md) for Windows, macOS and Linux.
The [desktop workflow](.github/workflows/desktop.yml) builds native previews
on each OS. Windows and macOS are experimental until tested on their hosts.
On Linux, run `cargo build --locked --bins` and
`packaging/linux/bundle.sh debug` to package a local preview in `target/dist`.
With Playwright and Chromium installed, `node tests/desktop.cjs` exercises
two temporary profiles using direct connections. Set `CHROMIUM` to override
the browser executable.

## Get Syzweft v0.30

| Platform | Download | Requirements |
| --- | --- | --- |
| Android | [Signed ARM64 preview APK](website/releases/Syzweft-0.30-Android-arm64-debug.apk) | Android 12 or newer and a 64-bit ARM device. Install as an APK. |
| Linux | [Portable desktop and CLI bundle](website/releases/Syzweft-0.30-Linux-x86_64.tar.gz) | x86-64 Linux with glibc 2.39 or newer. A Chromium-family browser is recommended. Install Zenity or KDialog for native file selection. |
| Source | [v0.30 source archive](website/releases/Syzweft-0.30-source.tar.gz) | Rust 1.99 for the locked build. |

Verify downloads against the [SHA-256 manifest](website/releases/SHA256SUMS.txt).
On Linux, extract the bundle and run `./start-syzweft`. It keeps your device data
in `${XDG_DATA_HOME:-$HOME/.local/share}/syzweft`. To open an existing desktop
profile, run `./start-syzweft --state /path/to/existing/state`. Desktop and CLI
development builds still accept their original state paths.

[Website](website/index.html) · [User guide](website/docs.html) · [Technical report](docs/technical-report.md)

## Start a conversation

In Internet mode, search for an exact **@username** and tap **Message**.
For a recipient with a registered mailbox, one check on the sending device
means you can disconnect. The recipient has up to seven days to pick up
the text. [See offline delivery](docs/account-backups.md#sending-while-someone-is-offline).

Run `cargo run --locked --bin syzweft-desktop` on Fedora, or open the v0.30 Android
debug app. Each person chooses a passphrase on first use and uses it to unlock Chats later. Choose
**New chat → Invite someone** to show a QR code or send a single-use link to someone you trust. On
Android, use **New chat → Add contact → Scan QR**, or tap the link where `syzweft://` URLs
are clickable. Confirm the contact to connect. Both apps also accept pasted
links or older invite codes under **New chat → Add contact**. Keep the sending device
reachable until the other person connects. Syzweft uses direct connections
with Iroh’s shared public relay as a fallback. Existing contacts stay paired. For
a self-hosted relay, enter the same HTTPS URL on both devices in advanced network
settings. The relay forwards encrypted traffic between reachable devices.
Without a hosted mailbox, messages stay in the local outbox. Queued messages
retry when both devices can connect, including after reopening Syzweft and
unlocking. Android also refreshes routes and retries when the default network changes.

### Incoming messages and calls in the development preview

Unlock the updated Android app online once and allow notifications. Check
**Settings → Background delivery** for Android push status. Open both peers
together once for a call route exchange. The Android preview uses Firebase
Cloud Messaging (FCM) with the standard Android battery settings. A hosted
primary account registers its device token with the Syzweft Worker. When
push is connected, swiping the task away closes the active session and
stops the live receiver. The next alert can arrive without an open app window. A manual
Android force stop requires reopening the app.

For queued direct messages and hosted file offers, FCM carries an inbox
hint with device-specific digests. Message text, photos, audio and filenames
stay out of the push payload. When notification previews are enabled, Android
shows the sender from local contact data and can fetch a batch of sealed
messages to decrypt a preview on the device. A preview never acknowledges
delivery. If the fetch is unavailable the alert may initially show only the
name. **Settings → Privacy → Notification previews** hides the name and
content when switched off. App lock also hides previews. Android and desktop
notification history can retain previews after they appear. Incoming calls use short-lived, signed, sealed
envelopes. Routing information, including device IDs, call type, time and
group ID when applicable, is visible to the push transport. The phone checks
the sender against its existing contact and linked-device policy.

On Android, **Settings → Background delivery → Full-screen calls** opens
the system permission on Android 14 and later. With permission, a call can
wake a locked screen. Allow the microphone and, for video, the camera before
testing. Answering uses the call screen without unlocking the phone.
Tap the ongoing call notification to return to a call. If the phone is
locked and camera permission is missing, incoming video can be answered
with audio only. Live media requires connectivity.

By default, after signing in, Android Keystore protects a local copy of the
device key for quick resume. The app can reopen the encrypted store on this
device without prompting for your password. A lock-screen answer restricts
the native interface to call actions until the main app opens. **Lock Syzweft**
removes the saved session until the next sign-in. Enable **Settings → Privacy
→ App lock** to require authentication on each cold start, including when
answering a call after closing Syzweft. Existing biometric users keep this
protection. Switching off app lock also disables biometric unlock.
Android settings, device policy and connectivity can delay or prevent delivery.

The standalone APK, direct-only mode and devices without push registration
use the live Android receiver. Direct group traffic and unhosted files still
need a reachable device. See [the push build instructions](hardware/android/push/README.md).

The receiver uses an Android Keystore-wrapped transport credential independent
of vault keys and biometric unlock. It authenticates the sender, checks paired
contacts and group membership, and persists the sealed packet before sending a
receipt. A receipt means stored, not read. Sender, destination, group, time and
call routing hints are visible to the receiver. It protects those fields on disk
as well. Only the unlocked vault holds the age PQ identity for decrypting bodies.
Locked delivery is bounded to 512 packets of up to 64 KiB each. This preview
has not had an independent security audit.

On Linux, keep the desktop process running and the vault unlocked. Install
`notify-send` for desktop alerts when Syzweft is out of focus. Standalone
transfers are under **Settings → Developer & File Tools**. They use a separate
default relay so they can run alongside chat.

Use **Attach file** in Messages to share an original-quality file. Syzweft keeps an
encrypted copy on the sender and queues a small file offer in the conversation.
Choose **Save file** to export a copy. The public service removes an encrypted file when all participating devices confirm a saved copy. Files are limited to 512 MiB each and expire after 14 days if confirmations are missing. Private Linux hosts keep copies for 30 days. Interrupted direct
downloads can resume from verified bytes. After a download, you can save another
copy from the encrypted local cache even if the sender has gone offline.

## Read a document

Select a file name in a chat or in **Shared media → Docs**. Syzweft retrieves
the original on first open and uses the encrypted local copy on later opens.
The reader supports PDFs up to 64 MiB and UTF-8 text, Markdown, SVG and common
source files up to 1 MiB. Code appears as text. Markdown formatting is basic.
Desktop PDF display uses the browser's PDF viewer. Android supports page
navigation and pinch zoom. Use **Save** for larger or unsupported files.

## Unread messages and alerts

Unread counts stay on the device and clear when you reach the latest messages
in the open conversation. Use **Chat options → Mute message alerts** for a DM
or group. Muting keeps messages and unread counts available and leaves call
alerts enabled.

## Typing indicators and read receipts

Open **Privacy** in the Linux chat list or **Settings → Chat privacy** on
Android. Typing indicators and read receipts are separate switches and both
start off. Each device needs v0.30 or later and the matching switch enabled
to exchange that signal in DMs and groups.

Typing shows who is composing and expires after about five seconds without
activity. Syzweft marks a chat read when you reach the latest messages while
the chat is active. A DM shows **Read** and a group shows how many recipients
have sent a read receipt. Receipts wait in your encrypted local outbox if the
original sender is offline. Turning read receipts off clears any unsent
receipts and keeps unread badges working locally.

## Reply and find messages

Open **Message options** on desktop or from the message selection menu on
Android, then choose **Reply**. Replies work in DMs and groups, including when the reply has to wait
in the sender's outbox. Each device shows a quote from its own history when it
has the original. Older clients still receive the reply text.

Open **Chat options → Find in chat** to search message text, file names, and
voice notes across the conversation's local history. Choose a result to jump
there, then use **Back to latest** to resume the current conversation.

## Edit, delete, and react

Open **Message options** in a DM or group to add or remove a reaction. Use
**Edit** on your own text messages or **Delete for everyone** on your own
messages and attachments. Changes are stored on your device and retry when
recipients are reachable. Use v0.29 or newer on both ends for updates to sync.

Deleting replaces the message with a tombstone in Syzweft. Copies already
saved or exported by recipients remain under their control.

## Move chats to a new Android phone

1. On the new phone, install Syzweft v0.30 and choose **Move chats** before
   unlocking or creating a device identity. Enter the old phone’s passphrase.
2. On the old phone, choose **Move chats** on the unlock screen or in app options.
   Scan the new phone’s QR code and confirm the old passphrase.
3. Keep both apps open until the move finishes. Unlock on the new phone with the
   old passphrase.

The move transfers the chat identity, history, group membership, queued
messages, locally cached chat attachments, and chat network preferences.
History and the chat identity stay encrypted on disk. The QR starts an authenticated direct or live-relayed
connection, without a cloud inbox. The destination must be fresh. The old phone
keeps its encrypted copy and stops opening chats after it commits the move.
For a direct-only move, use the same local network. To move through a custom
relay, enter that relay in the new phone’s connection settings before showing the QR.
If confirmation is lost, try unlocking on the new phone first. If the move did
not install, show a fresh QR on the new phone and retry from the old phone.

## Start a group

In Chats, choose **New chat → New group**, name it, and select at least two paired contacts.
Each member can send text and offer original-quality files to the whole group.
Deliveries are tracked per person and retry from the sender's device. Recipients
choose **Save file** while the sender is reachable. Use the same current preview on all devices. In **Group info**, the
owner can invite contacts, remove members, and grant or revoke admin access.
Admins can rename the group and remove regular members while the owner is
reachable. Members can also leave from **Group info**. Roster changes sync
directly when devices reconnect. New members receive future messages and files.

## Voice notes and calls

Use **Record note** in a DM or group to send a recording of up to two minutes.
Voice notes use the same encrypted delivery and offline queue as attachments.
Select **Play voice note** to listen inside Syzweft.

Use **Voice call** or **Video call** in a DM or a group of up to six people.
Call signaling goes through Syzweft’s authenticated connection. WebRTC tries a
direct media path first. When one is unavailable, Syzweft automatically carries
the live encrypted media through its existing Internet relay path. The local
call gateway is scoped to the active participants and stores no media. Use
the current preview on both ends for the automatic fallback. Keep the call screen open on
Android during a call. Missed live invitations expire.

## Preview scope

This is the signed Android debug build and the Fedora-built Linux preview.
The build and automated chat workflows have been exercised. Physical Android
background delivery, live calls, and two-phone migration still need current
release validation. Store distribution, native iOS, Windows and macOS packages,
and independent security review remain open.

## Run the prototype

Build with Rust and Cargo.

```sh
cargo build --locked
```

Get the two public device IDs. On one computer, use two state folders. On two computers, run the relevant command on each.

```sh
cargo run --quiet -- --state .syzweft/alice id
cargo run --quiet -- --state .syzweft/bob id
```

Choose a device passphrase on first use. Syzweft writes new identity keys only in encrypted form. To protect an older plaintext key, run `cargo run --quiet -- --state .syzweft/alice protect-key` for the state folder that contains it. This keeps the device ID and replaces the active key file. Keep the passphrase and encrypted key backed up. An older backup may still hold the plaintext key.

Verify the full IDs with each other in person or over a trusted channel. In Bob's terminal, replace `ALICE_ID` with Alice's public device ID.

```sh
cargo run --quiet -- --state .syzweft/bob receive --from ALICE_ID --output received.szw > invite.json
```

Bob chooses a passphrase for the encrypted file. Leave Bob running. When `invite.json` contains a JSON object, make it available to Alice. The invite contains Bob's public key and network addresses. In Alice's terminal, substitute Bob's verified ID and use the path to the invitation file.

```sh
printf 'Hello from Syzweft\n' > message.txt
cargo run --quiet -- --state .syzweft/alice send --to BOB_ID --invite invite.json --input message.txt
```

Both peers need Syzweft v0.6 or another compatible client that negotiates the
`X25519MLKEM768` hybrid TLS key exchange. A classical-only connection cannot
carry a file. Device IDs still use Ed25519 signatures.

Bob stops after saving one sealed file. Use a fresh output path and invitation for each new transfer. On separate computers, start on the same trusted LAN with UDP permitted between devices. If a direct path is unavailable, the transfer fails.

To create a readable copy, enter Bob's receive passphrase when prompted.

```sh
cargo run --quiet -- export --input received.szw --output received.txt
```

Keep the sealed file and passphrase for future exports.

## Resume an interrupted transfer

Start Bob's receive command again with the **same output path, receiver passphrase, and sender ID**. Share the newly generated invitation. Start Alice's send command again with the unchanged source file, Bob's same device ID, and the new invitation.

The receiver keeps encrypted records in a hidden `.syzweft-*.szw.part` file beside the destination. It reuses the authenticated prefix and drops a damaged or unfinished tail. The finished file appears after the whole payload matches the sender's SHA-256. Linux and Android publish it with an atomic rename that refuses to overwrite an existing file. Other targets use a hard link and need filesystem support for it.

Run the Linux regression checks with `python3 tests/resume.py` after building.

## Queue a file while the recipient is away

```sh
JOB=$(cargo run --quiet -- --state .syzweft/alice queue --to BOB_ID --input message.txt)
cargo run --quiet -- --state .syzweft/alice outbox
```

Choose a strong passphrase when Syzweft prompts. The queue command saves an encrypted copy under Alice's state folder and prints the job ID. Bob can be offline. When Bob is ready, start his receive command and share a fresh invitation as above. Retry the queued job using the same passphrase.

```sh
cargo run --quiet -- --state .syzweft/alice retry --job "$JOB" --invite invite.json
```

Queueing needs space for a full encrypted copy. Syzweft can read that copy while sending without writing a temporary plaintext file. After a receipt it records delivery and removes the queued copy. Failed attempts stay pending. Losing the passphrase means Syzweft cannot unlock that job.

The outbox listing shows the recipient ID and status for new jobs. The file name and digest stay in the encrypted copy. Older jobs still appear as `legacy plaintext` and can be sent as before. Older received files and checkpoints may still be plaintext. For automation, `--passphrase-stdin` reads one line per needed secret. For `receive` and an encrypted `retry`, supply the device passphrase first and the file or outbox passphrase second.

## Use an explicit relay in the CLI

The command-line file transfer workflow defaults to direct-only. Chat and the
in-app file tools can use a bundled public Iroh relay address or a compatible
self-hosted relay configured in connection settings. If you operate a reachable Iroh-compatible HTTPS relay, pass its URL explicitly on both devices. Use Bob's fresh invitation when Alice sends or retries.

```sh
cargo run --quiet -- --state .syzweft/bob receive --relay-url https://relay.example --from ALICE_ID --output received.szw > invite.json
cargo run --quiet -- --state .syzweft/alice retry --relay-url https://relay.example --job "$JOB" --invite invite.json
```

The address above is a placeholder. Syzweft checks that the relay advertised in the invitation matches the URL Alice supplied. The relay forwards encrypted packets while both devices are reachable. If no path can connect, the job stays in Alice's outbox.

## Project direction

Syzweft owns its transfer protocol and local outbox. The next research goal is to resume a verified file across changing network paths and user-owned devices while sending as few bytes twice as possible. The prototype still uses Rust, Iroh/QUIC, and standard cryptography. The app uses Iroh public relays by default when a direct path is unavailable. It runs without a hosted message database, including when you choose a self-hosted relay or enable direct-only mode.

[Technical report](docs/technical-report.md) · [Apache-2.0 license](LICENSE)

## Hardware signing test

The Android developer APK generates a P-256 signing key in Android Keystore. The
desktop verifier checks its signatures against fresh challenges. The Fedora TPM
probe uses a temporary TPM key and does not provision or clear the hardware.

Build from the repository root with Java 17, the Android SDK and NDK, and the
Rust `aarch64-linux-android` target installed. Set `SYZWEFT_NDK_BIN` to the NDK
LLVM host toolchain's `bin` directory.

```sh
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$SYZWEFT_NDK_BIN/aarch64-linux-android31-clang" \
CC_aarch64_linux_android="$SYZWEFT_NDK_BIN/aarch64-linux-android31-clang" \
AR_aarch64_linux_android="$SYZWEFT_NDK_BIN/llvm-ar" \
cargo build --config hardware/android/media-profile.toml --locked --target aarch64-linux-android --lib
bash hardware/android/build.sh /tmp/syzweft-android-build \
  target/aarch64-linux-android/debug/libsyzweft.so
adb install -r /tmp/syzweft-android-build/syzweft-debug.apk
python3 hardware/probe.py android --adb adb
python3 hardware/probe.py tpm
```

Reuse the output directory of an earlier APK build to keep the same local
Android signing certificate when upgrading an installation that already owns
the Keystore key. A first-time install can use a new build directory.

### Native x86-64 Android emulator

Install the Rust `x86_64-linux-android` target for an x86-64 emulator.
Running the ARM build through translation can stall network discovery during
setup. The APK builder reads the ABI from the supplied JNI library. Set
`PREVIEW_DIR` to your existing preview build directory to reuse its key.

```sh
CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$SYZWEFT_NDK_BIN/x86_64-linux-android31-clang" \
CC_x86_64_linux_android="$SYZWEFT_NDK_BIN/x86_64-linux-android31-clang" \
AR_x86_64_linux_android="$SYZWEFT_NDK_BIN/llvm-ar" \
cargo build --config hardware/android/media-profile.toml --locked --target x86_64-linux-android --lib
SYZWEFT_SIDE_BY_SIDE=1 bash hardware/android/build.sh "$PREVIEW_DIR" \
  target/x86_64-linux-android/debug/libsyzweft.so
adb -e install -r "$PREVIEW_DIR/syzweft-debug.apk"
```

### TPM probe

The physical TPM command needs access to `/dev/tpmrm0`. To test the Linux
signing flow without that access, run `python3 hardware/probe.py simulator`
with `swtpm` installed. A simulation reports its backend explicitly. These
tests exercise signing independently of the current transport identity.

## Test phone approval of a laptop

Build and install the signing test APK above. With the phone authorized over
USB and the laptop TPM accessible, create a request for a Syzweft device ID.
Use a new directory to hold the laptop's TPM-wrapped key and signed approval.

```sh
python3 hardware/link.py request /tmp/syzweft-link --device-id LAPTOP_DEVICE_ID
python3 hardware/link.py show /tmp/syzweft-link
```

Unlock the phone. Compare its pairing code with the one printed on the laptop
before tapping **Approve laptop**. Finish while the request is valid.

```sh
python3 hardware/link.py finish /tmp/syzweft-link
python3 hardware/test_link.py
```

The test uses USB to pin the original phone key and carry the request and signed
approval. The resulting link directory contains `approver.der`, the original
phone's public signing key, and the laptop's approval and TPM-wrapped key.

## Require phone approval for file transfers

On the receiver, use a copy of `approver.der` obtained from the original phone
over a trusted channel. On the linked Fedora laptop, use the same Syzweft state
folder you used to get `LAPTOP_DEVICE_ID`. Run with access to `/dev/tpmrm0` and
the `tpm2-tools` commands installed.

```sh
# Receiver
syzweft --state RECEIVER_STATE receive --from LAPTOP_DEVICE_ID \
  --require-approval-from approver.der --output received.szw > invite.json

# Linked Fedora laptop, after getting the receiver's invitation
syzweft --state LAPTOP_STATE send --to RECEIVER_ID --invite invite.json \
  --device-link /tmp/syzweft-link --input message.txt
```

For a queued file, use `retry --job "$JOB" --invite invite.json --device-link
/tmp/syzweft-link` with the same laptop state. The receiver checks the phone's
signature, then asks the laptop to sign a fresh challenge using the approved TPM
key. It accepts the file only after both checks pass. The five-minute pairing
window applies when issuing the approval. Existing approvals stay usable while
the receiver continues to trust the approving key. Start a receiver with the
approval flag whenever you want this requirement. Direct-only remains the
network default for both modes.

## Send a file from the Android app

Open **Syzweft**, set a device passphrase, and tap **Show phone ID**. Use **Copy
phone ID** to take this app's transport ID to the laptop. Use the original
trusted phone public key from pairing, or tap **Save public key** and take the
resulting `syzweft-phone.der` to the laptop over a trusted channel. The app's
transport ID comes from the app's private state directory. An earlier shell
prototype used a different state directory.

```sh
syzweft --state LAPTOP_STATE id
syzweft --state LAPTOP_STATE receive --from PHONE_DEVICE_ID \
  --require-phone-key syzweft-phone.der --output received.szw > invite.json
```

On your phone, enter the verified laptop ID. Open `invite.json` in Syzweft's
invitation picker or paste its contents. Tap **Choose file**, select a document,
and tap **Send file**. The app shows confirmation after the laptop saves the
file. The laptop command `syzweft export --input received.szw --output NAME`
unlocks a readable copy using the receiver passphrase.

The Android sending screen uses a direct network connection and runs without
ADB once installed. Keep it open during a transfer. Use a fresh receiver
invitation if the laptop receiver restarts. The developer APK currently packages
the 64-bit ARM Android build.

## Send from the Android terminal prototype

The terminal build still supports `--android-keystore` through the developer
APK's signing instrumentation. Start the laptop receiver as above using the
terminal build's phone ID, then use the laptop's invitation and verified ID.

```sh
syzweft --state PHONE_STATE send --to LAPTOP_DEVICE_ID --invite invite.json \
  --android-keystore --input photo.jpg
```

The same `--android-keystore` flag works with `retry`. The debug shell asks the
APK to sign using its existing Keystore key. The laptop checks the proof before
accepting the file. This workflow uses the developer test APK and terminal build.
