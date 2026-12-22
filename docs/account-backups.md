# Accounts and chat recovery

## Default service

**Sign up** takes a username and a password of at least 15 characters and a browser passkey on the public service. Paste the one-time code into the app within three minutes. Keep both credentials available for future sign-ins. Save the password securely. There is no reset. Your sign-in name is also your @username. Change your display name, photo or bio in **My profile**. [The account service](../packaging/cloudflare/README.md) stores a username digest, verifier, encrypted identity and encrypted profile. Wait for the encrypted profile upload to finish before clearing app data. Photos lost before the first successful upload require a surviving copy.

**Find me by username** is on by default for new accounts. Existing accounts keep their saved setting. Change it under **Settings → Privacy → Find me by username** on your main device. When enabled, this shares your public messaging address with people who look up your exact name. Anyone who knows or guesses the name can start a chat while you’re offline. In Chats, type the exact @username or just the username. Unmatched single words that fit the username format are checked against the directory after you pause. A local match stays local unless you use @ or press Search. A matching directory entry fixes unnamed contacts without replacing your saved nicknames. Tap **Message** to start a chat or **Open** for an existing chat. Switching discovery off removes the listing after upload. Existing contacts remain connected.

### Sending while someone is offline

The recipient must first open and unlock the updated main app in Internet mode so it can register its mailbox key. If a direct connection fails or is slow, the account service can hold encrypted one-to-one messages and file offers for up to seven days. On the sending device a clock means the message is still pending locally. **One check** means the server accepted it and you can disconnect. **Two checks** mean a recipient device reported saving it. The recipient can collect queued texts by opening and unlocking their main app online during that week.

This queue excludes group messages and calls. A receipt for a file means the offer reached a device. It does not confirm that someone downloaded the file. Clearing app data can lose the local key needed for pending texts. Logging in alone does not recover that key. The mailbox is temporary and cannot restore chat history.

On another device choose **Log in** with the same credentials. Leave both updated apps open and unlocked in Internet mode for the first sync. The new installation generates a separate device key. The password-unlocked account key signs its enrollment request locally. The original device verifies the request and authorizes direct sync. If the original device is offline, the new device retries while unlocked. It cannot fetch history from the account server.

You can have one primary and one companion. Signing in on a new companion replaces the previous companion once the primary receives the request. Anyone with your password can authorize a device and sync your history. Disconnect a companion from Settings on the original device. Revocation stops future sync and leaves already downloaded data on the other device. Unlocking an existing profile works offline.

If the original installation is permanently gone, import a backup before signing in. Without a backup, select the cleared-data option at login to restore the account and profile with empty history. On Android, if already waiting for sync, choose **Settings → Restore this phone**, verify your account password and choose **Restore as main phone**. The previous pending installation stays encrypted in app storage. This option is only for a lost original installation. Do not keep two primary installations running.

**Save an encrypted backup before clearing app data or uninstalling.** On [Android](android-backups.md) choose Settings → Back up chats. On Linux lock the primary profile, then choose Device settings → Back up chats. Choose a new file and keep your password separately. You can upload the encrypted .age file to your own storage. Save new copies as your chats change. The service cannot recover missing exports.

**Restore before signing in** from Device settings → Restore from backup on a fresh installation. Use your saved file and original password. Close the old installation first. Manual snapshots include contacts, groups, chats and downloaded files and currently support 64 GiB and 65,536 files. Device history has no 16 or 64 MiB cutoff. It is still loaded into memory and rewritten on save. Large profiles depend on available RAM, storage and CPU. A full linked-device synchronization frame is limited to 64 MiB.

**Private hosts** are optional. A private invite or host ID is for independently configured installations. Only that separate service offers automatic remote snapshots and temporary attachment hosting. Existing enrollments retain their original host.

## Link a desktop to a phone

On the PC, choose **Log in → Log in with QR code**. On Android, open **Settings → Linked desktop**, scan the code on your own computer and approve. The code expires after two minutes. Once the phone has verified the login, set a PC password of at least 12 characters to protect the local copy. Leave both apps open until your chats appear.

The PC has a separate encrypted store and its own device key. After restarting or locking, open **Device settings** in the top right and choose **Open chats paired by QR**. The link has no eight-hour timer. The PC password stays on the PC. Keep it safe. Your regular laptop account stays separate.

Updated contacts learn the signed desktop address from either device. Once they have it, the linked PC can exchange messages and files, place voice and video calls, edit your profile and change local preferences while the phone is offline. Internet mode uses the configured relay. Direct-only mode needs a local route. Add contacts, manage groups and configure account recovery on the phone.

When both devices are unlocked and reachable, they sync message history and copy missing attachments from each other's private storage. Each device encrypts its own copy. Keep them connected until **Syncing** finishes. An offer that neither device has downloaded yet will still need a source.

Use **Lock** on the PC to close its local store. To revoke the link, choose **Settings → Linked desktop → Disconnect desktop** on the phone. Keep the phone online so contacts can receive the new authorization. Revocation cannot immediately reach offline peers or erase copies already saved on the PC.

## Receiving files after the sender goes offline

With a hosted account in Internet mode, send a photo, video, document or voice note in a direct chat. A linked PC needs one sync with the updated main device to receive upload permission. Keep the sending app open until the clock changes to a check. For offline delivery the app uploads the encrypted file first, then queues the offer. An interrupted upload can resume at the last complete part.

The recipient has seven days to collect the offer on their main device. The service deletes the encrypted file when the sender’s and recipient’s main devices and their linked devices have each confirmed a saved copy. Opening a preview counts only if the app saved the complete verified original. No extra export is needed. If a device stays offline or a confirmation never arrives, the file expires after 14 days from the last completed upload or upload retry. A device linked after deletion can still sync the file from another device that kept it.

Each main device reports its current linked device when confirming a copy. When a link changes, the main device needs to reconnect to update that information. The service keeps a random file ID for 14 days after deletion so a retry cannot recreate the file. This is separate from the message delivery receipt.

Once the message has synced to a linked device, either device can open or save the file independently while it is still hosted. A device with a completed download can reopen it offline. Use **Save** on a document or the download control in the media viewer to keep an exported copy outside the app.

The public service allows up to 512 MiB per file and 768 MiB of active transfers per sending account, subject to available hosting capacity. If a file is too large or storage is exhausted, keep both sides online for a direct transfer. Deleting a message does not revoke an existing file reference.

### Private Linux file host

A sender enrolled with a reachable private Linux backup host can send a file from the phone or linked PC. On first link, let the PC sync with the enrolled phone so it receives permission to upload attachments. Syzweft uploads an encrypted copy before sending the file offer. Once the recipient has the offer, they can open or save the file while both sending devices are offline. The host must stay reachable. A laptop asleep or off the local network cannot serve a direct download. The host does not queue chat messages for offline contacts.

The host serves copies for 30 days with a 2 GiB storage limit per upload bucket, including encryption overhead. Expired copies are removed on subsequent uploads to that bucket. The limit is separate from the backup quota. Anyone with the full attachment reference from the message can retrieve and decrypt the file while it is available. Deleting a local message does not revoke that reference.

If hosting is unavailable, including for local accounts, updated recipients automatically save direct transfers of up to 512 MiB before acknowledging delivery. This can use mobile data. Larger unhosted transfers require an explicit download while a sending device with the file is reachable. If a hosted copy expires, the app tries the sender. Completed downloads remain available in private app storage until removed. Uninstalling or clearing app data can erase them.

## Private hosting only

The rest of this document applies only to private Linux backup hosts.

## Dedicated Linux server

For a small pilot, choose an always-on Linux host with persistent storage, a separate encrypted off-host backup and disk monitoring. The server must be able to reach the configured iroh relay. Keep the operator's access keys and the data directory off the client devices.

1. Build on the same CPU architecture and a compatible Linux distribution using `cargo build --release --locked --bin syzweft-backup`, then run `packaging/server/bundle.sh release`.
2. Extract the resulting Syzweft-Accounts archive on the chosen server. Run `sudo ./install.sh` there. This creates a system service, starts it, and enables it at boot. Check `systemctl status syzweft-accounts`. The default mode requires a registration invite.
3. Preserve `/var/lib/syzweft-accounts`, including the server key, invite and account subdirectories. Verify that the public ID in `address` remains unchanged after restarting. A new key produces a different service identity. Test disaster recovery on a separate network before accepting real users.
4. To run a managed pilot on an isolated network, set `SYZWEFT_BETA_SIGNUPS=1` in `/etc/syzweft-accounts.conf` and restart the service. Use the build settings below. Restore invite-only mode by removing that setting and restarting the service. Existing accounts can still authenticate.

The host limits login failures per account, per source and globally over a rolling minute. In managed mode it also limits registrations to three per source per minute. Relay source IDs can change. Counters reset on restart. These controls do not establish a person's identity or replace abuse handling for a public launch. The operator must restrict network access, monitor storage and verify restores before opening registrations.

## Managed beta builds

The operator sets `SYZWEFT_ACCOUNT_SERVER` to the persistent host's public ID when building both clients. Linux also accepts a runtime override. Only the public address belongs in the build. Keep the invite and server key private. Without a configured endpoint, clients show private server fields. Keep the endpoint stable across releases.

For a controlled test, run `SYZWEFT_BETA_SIGNUPS=1 ./syzweft-backup /path/to/private/directory --direct` and set the client variable to the address printed on startup. This allows **anyone who can reach that endpoint** to register without an invite. Use an isolated network. Beta mode caps registration at ten accounts and limits uploaded objects to roughly 1 GiB per account across retained generations and temporary uploads. It has no user verification, abuse monitoring or automated storage reclamation for abandoned registrations. Keep it off on public networks. The normal host uses invite-only registration.

## Choose a host

Use an always-on machine with enough disk space for two generations plus temporary uploads. A laptop works while it is awake and signed in. A backup on the same laptop protects against removing the app, but losing the laptop also loses that backup.

On the chosen Linux host, run `./enable-backup-host` from the extracted Linux package in a terminal. This installs a per-user systemd service, starts it and enables it on login. It uses the public iroh relay configured in Syzweft and can accept direct network connections. Only share the registration invite with trusted users. The invite is reusable and the preview has no per-account disk quota. For a private trial use a separate host or a disk with a quota.

- Copy the public server ID from the terminal or `~/.local/share/syzweft-recovery/address`.
- Open `~/.local/share/syzweft-recovery/signup-code` locally to copy the private invite code. Keep it out of chat and logs.
- Preserve the whole recovery directory, including the server key, independently of the messenger. Never copy the server key to clients.
- Check with `systemctl --user status syzweft-backup`. Stop hosting with `systemctl --user disable --now syzweft-backup`. This keeps the stored copies.

For a temporary direct-network trial run `./syzweft-backup /path/to/private/directory --direct` instead. Use the printed ID including the address and port. On restart, the host reuses its saved port and prefers its former IPv4 address when available. A network change can still make the saved address unreachable.

## Enroll an existing local profile

1. Unlock the existing chats or complete first-time device setup. Download any incoming attachments you want to keep.
2. Open **Settings → Account & backups**. Choose a unique account name, paste your private invite code if prompted, and confirm your current device passphrase. Select **Enable automatic backups**. Use a different account name for each independent messaging identity.
3. Keep the app unlocked and online. Check for **Up to date** and a completed backup time. Before uninstalling, use **Back up now** after your latest changes and wait for completion. Keep an independent manual copy for important data.
4. Save the account name, server ID and original passphrase outside the app. There is no password reset. The invite is only needed for registration.

The unlocked client checks for changes about every 20 seconds and retries failures. Mobile data can be used. Files still offered by another person, unsent drafts, local exports, biometric credentials, locked inbox items awaiting processing and preview caches are outside the snapshot. The backup includes the identity, chat history, contacts, groups, network settings and completed attachments in the app. The preview allows up to 64 GiB and 65,536 files. A large interrupted upload may restart.

## Recover on Linux or Android

Close the old installation. Choose **Log in** on a fresh installation before creating another identity. Enter the account name and original password. Private builds also ask for the server ID. Keep the host online and allow space for the entire snapshot. Syzweft checks the downloaded data in private staging storage and refuses to replace an existing profile. A successful recovery transfers backup writing to this installation. It does not disable messaging on the old device. Never run two active copies of one messaging identity.

## Implementation and limits

The Rust client uses scrypt with the host identity and account name in the salt. It derives separate authentication and encryption material. The host receives an authentication credential over a pinned iroh connection and stores its hash. It can see names, sizes and timing. A stolen verifier permits offline password guesses. Use a long unique passphrase. This preview has no passkeys, independent recovery key, device approval or remote sign-out.

Clients seal the manifest and 4 MiB blocks with XChaCha20-Poly1305 using random nonces. Unchanged files reuse encrypted blocks. The server publishes a revision after receiving its referenced objects and retains one prior revision. The UI restores only the latest revision. This is a trusted private-host preview. Public signups, adversarial server rollback protection, production quota management, distributed abuse prevention, long-running network interruption handling and independent security review remain open.

Run `cargo test --locked --lib account_reinstall` for corruption, overwrite, identity, attachment and writer tests. After building both binaries, run `SYZWEFT_PROFILE=debug node tests/account.cjs` with Chromium and Playwright for desktop enrollment and recovery.

## Companion checks

Run `cargo test --locked --lib` to exercise pairing, offline desktop use, file sync with missing items, hosted downloads after both senders close, profile changes, call signaling and unlinking. Run `tests/companion/run.sh` with a connected test phone, the debug desktop binary, ARM JNI library, `ANDROID_HOME`, `ANDROID_SERIAL` and Playwright. The disposable Android package decodes real desktop QR pixels, exercises task exit and lock, exchanges messages and checks that the desktop stays linked. The test opens three phone documents on the PC while the phone app is locked, then checks the contents of a desktop document on Android after reconnection. If the phone freezes the background test, bring Syzweft E2E to the foreground. Two desktop browser sessions then exercise voice and video calls using synthetic audio and video. This skips the camera scan, the approval tap and a call using physical phone hardware.
