# Account identity and chat recovery

The [self-hosted account preview](account-backups.md) implements passphrase-based enrollment, single-writer backups and fresh-install recovery. The passkey and device-management work below remains proposed.

Proposed launch design for Android and desktop. This is a plan. The current Android recovery instructions are in [Back up and restore Android chats](android-backups.md).

## What a person should see

A fresh install opens with **Welcome to Syzweft**. Give returning users a path before showing any password fields.

| Choice | Next screen | Expected outcome |
| --- | --- | --- |
| Create account | Choose a display name, set up sign-in, then protect chat history | New account with a stable ID |
| Sign in and restore | Sign in, see the last completed backup date and size, then select a recovery method | Same account and a clear indication of which messages can be recovered |
| Transfer from another device | Approve the transfer on the old device | Current history moves without uploading it |
| Import a backup file | Select an existing .age file and enter its original passphrase | Existing users keep their identity and saved history |

On a recognized installation, show **Unlock Syzweft**. Keep biometric unlock and the local passphrase. Let users opt into showing their name and avatar while locked. Keep connection settings under Advanced.

## What identifies a person

Today, the public ID comes from a randomly generated key in [identity.rs](../src/identity.rs). A passphrase unlocks the stored key. A handle is editable profile text. Two people can choose the same handle. Neither the handle nor retyping the passphrase on an empty installation recovers the old ID.

Introduce an account ID that stays stable across installations. Keep a separate list of authorized devices with their own messaging identities. Let users review devices, see the last active time, and revoke a lost device. Use a passkey for account sign-in and offer approval from an existing device. Treat an email address as an optional account lookup and recovery contact. Changing a display name or handle must never change the account or reroute a conversation.

Existing installations should enroll from an unlocked session and prove control of the existing identity. Keep the original contact and group references during migration. Never merge two histories based on matching names, email addresses or handles. Have contacts confirm unexpected identity changes.

## What survives deletion

Account sign-in locates the account and its encrypted backup. Reading old messages also requires a trusted device or a separately saved recovery key. A recovery key alone cannot reconstruct missing messages. Show the user when each step is complete.

- **Old device available** — Prefer a direct transfer. Keep the source usable until the destination has verified and committed the transfer.
- **Only a backup available** — Restore the last verified snapshot. Show the cutoff time before continuing. Restore chats and membership first, then fetch backed-up media on demand.
- **Signed in without a recovery key** — Offer approval from another device or import a local backup. Do not silently create a replacement identity or overwrite the old backup. Explain the consequences before starting over.
- **No copy anywhere** — Explain that the old history is unavailable. A new account cannot recreate it.

## Delivery order

1. **Fix first run using existing capabilities.** Surface Android Restore and Move before account creation. Add local backup export and import to Linux using the existing Rust snapshot format. Show the last successful export and a reminder if no copy has been made. Keep unlock available offline. Never display a sign-in option until an account service exists.
2. **Add recoverable accounts.** Build a small self-hostable account service for sign-in, device approvals and revocation. Define how peers verify device changes, how old clients behave, and what happens if the last trusted device is lost. Keep one active installation per existing identity until these rules work. Copying the same device key to two active clients is not multi-device sync.
3. **Add opt-in automatic backups.** Store encrypted snapshots separately from the live relay. Generate a recovery key on the client and confirm the user has saved it. Back up changes incrementally. Give users Wi-Fi, media and storage controls. Keep a prior verified generation until the next one is complete. Show pending, failed, stale and completed states. Never store the local passphrase on the service. The [current backup](../src/chat/migration.rs) locks the app and requires the passphrase, so it needs a new background-safe design before scheduling it.
4. **Prove recovery before launch.** Exercise reinstalls on a real test phone and Linux using disposable identities. Compare IDs, contact continuity, groups, messages, queued sends and media before and after. Test interrupted uploads, wrong keys, corrupt files, insufficient space, revoked devices and concurrent restores. Require a successful new message exchange with an existing contact after recovery. Verify that account reset alone cannot expose old history or replace a good backup.

## Launch decision

Offer automatic encrypted backup during setup, with a clear local-only option. If a user skips it, show **Chats only on this device** in Settings. If enabled, show **Backed up through [date and time]** only after the backup is verified. Before enabling hosted storage, decide who operates it, what metadata is retained, storage quotas, deletion rules and how to fund media storage.
