# Back up and restore Android chats

Your [account](account-backups.md) restores your identity. Use a manual export to recover messages and downloaded files.

**Before uninstalling**, open **Settings → Back up chats → Choose file**. Pick Google Drive if offered by the system picker, or a local folder such as Downloads, confirm your device passphrase and keep Syzweft open until it says **Backup saved**. The app locks while saving. For a cloud destination, confirm the file has finished uploading in the provider app before removing Syzweft. Keep the resulting `.age` file and your passphrase safe, separately. Save another copy off the phone if you also want protection against losing the phone.

Each backup is a manual snapshot. It includes your identity, contacts, groups, history, network preferences and files already stored by Syzweft. Download any incoming files you want to keep before making the backup. Later messages, unsent drafts and biometric credentials are outside that snapshot. The date in Settings records the last successful export. It cannot tell if you have since moved or deleted the file.

**After reinstalling**, choose **Device settings → Restore from backup** on the welcome screen before signing in or creating a new identity. Pick the file and enter the original device passphrase. When restoration finishes, unlock normally. Use one active installation per identity. If the original phone is still in use and you're switching phones, use **Move chats** instead.

Restoring requires a fresh installation and enough local space for the restored files. A failed backup can leave an empty or incomplete document. Keep the previous good copy and retry with a new name. If the app was already removed without a backup, this feature cannot reconstruct its deleted private files.

## Implementation and verification

The Android document picker supplies a document descriptor, which can also be a sequential stream. The Rust migration module writes its existing snapshot format inside an age passphrase stream. A restore uses a private staging directory, checks the encrypted stream to the end, opens the stored key and history, and publishes the directory without replacing existing data. Backup leaves the source identity active.

Run `cargo test --locked --lib offline_backup` to exercise a temporary reinstall, incorrect password, tampered file, overwrite protection and restored identity, message and attachment.
