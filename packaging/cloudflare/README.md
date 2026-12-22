# Syzweft identity service

The default Linux and Android account origin is `https://syzweft-accounts.syzweft.workers.dev`. Sign-up, login, profile recovery, profile updates and exact username search contact this service. Unlocking an older account also provisions profile sync online. The service also queues encrypted direct messages and temporarily holds encrypted attachments. Calls and groups use their existing delivery paths.

## Stored data and limits

The app normalizes a username, hashes it with the origin, and derives separate authentication and wrapping keys from the password with scrypt. The identity table stores a 64-character lookup digest, a 32-byte verifier and a 72-byte encrypted messaging identity. A separate profile table stores a scoped writer verifier, revision, encrypted profile up to 40 KiB and, only when discoverable, the public messaging endpoint. Exact lookup returns this endpoint. Discovery defaults to on for new accounts. Restored accounts retain their previous choice. The main device controls this in Privacy. Contact addresses and old messages are not included in the encrypted profile. The main device uploads profile changes, including edits received through device sync. Sign-in retrieves the identity and profile. Chats and media sync directly from the original device after login. An independent encrypted export is required to restore data if the original installation is lost. There is no password reset. The username digest is guessable, and a stolen verifier allows offline password guesses. Use a strong unique password. Cloudflare processes connection metadata including IP addresses. The Worker does not log requests or put IP addresses in the account table.

POST /v1/create (72 bytes) and /v1/login (empty) handle identities. POST /v1/profile authenticates a profile read and provisions its writer. POST /v1/save accepts updates with a scoped write token. POST /v1/find resolves an exact digest for a listed account. GET /health returns syzweft-identity-v1. Responses are marked private and no-store. Requests are throttled per IP per Cloudflare location (3 signup, 12 login, 20 profile operations and 120 total attempts per minute). Each of four SQLite Durable Objects also limits successful registrations to 30 per rolling minute, and throttles an account after six failed sign-ins in a one-minute window. A separate rolling limit allows five successful registrations per IPv4 address or IPv6 /64 over 24 hours. A salted network digest identifies each reservation. The registration counters survive restarts. Failed sign-in counters for existing accounts also survive restarts. These controls can slow legitimate users on shared networks and cannot prevent distributed abuse or quota exhaustion.

[Workers Free](https://developers.cloudflare.com/workers/platform/limits/) and [Durable Objects Free](https://developers.cloudflare.com/durable-objects/platform/pricing/) each have a 100,000 request daily allowance. Database operations and duration have separate quotas. The service is a pilot. It cannot handle a million fresh logins in a day. No million-device concurrency test has been run.

## Passkeys in preview 0.39

Public signup now requires a password plus a passkey. Use an updated browser and a passkey provider that can sync to the other devices you intend to use. Older accounts keep password login until the owner enables a passkey from Account & backups on the primary device. Upgrading a client does not enroll an account automatically. Local device unlock and pairing from an already authorized phone remain separate.

The browser opens `/passkey` on the account service origin. The username arrives in the fragment, which the page removes before beginning verification. The service receives the handle digest. The browser requests user verification, registers the credential and confirms possession with a signed assertion. SimpleWebAuthn checks the origin, relying party, challenge and verification flags. The browser gives the user a one-use code valid for three minutes. Paste it into Syzweft only. An existing account also needs its primary profile writer to enable this protection. A code for one handle or operation cannot authorize another.

The database retains a credential identifier, public key and signature counter. Challenges and hashed codes expire after three minutes. The service enforces passkey login before returning the encrypted identity for protected accounts. This does not change the encryption of previously downloaded data. Protect the password as well as the passkey. Losing either can prevent access after uninstall. There is no passkey replacement or reset flow in this preview.

A passkey verifies control of a credential. Someone can create several credentials, and device verification alone cannot enforce one account per human. Keep signup and sending limits in place. Browser codes can be phished. Never ask a user to share one.

## Offline delivery

The `/v1/mail/` routes shard inboxes by the first four hex digits of the destination device ID, separately from the four account shards, with a separate limit of 90 requests per IP per minute within the total request limit. Registration requires the account writer and a signature from the mailbox owner. It binds an account digest to a public device ID even when directory listing is disabled. Senders fetch a signed public recipient key and seal each text locally. The service sees the sender and recipient device IDs, packet size and timing. It stores up to 256 pending envelopes per mailbox and 48 per sending device per mailbox. Only the owner can pull and acknowledge packets. Only the signing sender can query their status.

For each signing device the queue accepts up to 12 new envelope IDs per five seconds and 45 per minute across inboxes. An identical sender, destination and ID can retry within the same window without spending another slot. The app also enforces both limits locally across sent chats and group posts, excluding personal notes. The hosted checks cannot stop a modified client from creating new signing keys. Each recipient also limits incoming requests locally.

Android can request the eight newest queued envelopes through the owner-signed `/v1/mail/recent` route. A preview does not acknowledge delivery. Regular pulls still deliver the oldest envelopes first.

Delivery expires after seven days. Acknowledgement clears the ciphertext and retains the result for seven days. An hourly alarm removes expired rows. Unlocked clients drain full batches quickly. Idle checks back off to 60–72 seconds with jitter. Ongoing use still consumes the free request allowance. Deploy the Worker with the MAIL, PARCELS and TRANSFERS bindings and the v2 migration before distributing the updated clients.

### Temporary attachments

A primary or synced companion can use the scoped upload token to reserve a file through `/v1/files/begin`. The service verifies the account at reservation, checks the bucket capability on writes and permits reads by random object reference only after completion. Requests are throttled separately to 240 per IP per minute. Ciphertext travels in authenticated 4 MiB parts, stored as rows of up to 1 MiB. Only a server-confirmed cursor advances the upload. After a lost upload response the client checks the cursor before replaying a part. Transient failures and incomplete downloads receive up to four retries with backoff. The client checks the advertised length and SHA-256 digest before publishing a download. The service sees sizes, timing and bucket and object identifiers. The message carries the filename and file key.

Each account has room for up to 768 MiB of reservations and 1,024 objects, with a 512 MiB individual limit. Incomplete uploads expire after 24 hours of inactivity. Complete files are deleted on the last verified copy receipt. A 14-day expiry from completion or upload retry bounds retention when receipts are missing. Each active bucket runs hourly cleanup. The provider’s shared quotas may run out sooner. Unlinking a companion cannot erase references or an upload token already copied from it.

### Confirming downloads

On reservation the uploader pins the two primary device IDs. A signed `/v1/files/saved` receipt binds a device to a bucket, object, owner, linked device, link revision and timestamp. Each primary reports its own roster. A companion may confirm first, but its signature only counts when that primary names the same device and revision. Blocking, missing or outdated clients can delay deletion until expiry. The service can see the public device IDs used for these confirmations. The signatures authenticate a device’s report, not the state of its disk.

A single transaction deletes the file, ciphertext parts and receipt records and saves only the random object ID with an expiry to reject retried uploads. This deletes the application’s active copy. It does not control storage-provider recovery snapshots or local exports.

## Operations

Run `npm ci` here before bundling. For local tests run `npx wrangler@4.176.0 dev --local --port 8879` then `node passkey-test.cjs` with Playwright and Chromium available. The test uses a virtual authenticator. For the older fixture scripts, restart with a fresh local storage directory and `--var LOCAL_FIXTURES:yes`, then run `node test.mjs`. Use `TEST_LEGACY=1 node passkey-test.cjs` in fixture mode to check owner enrollment. The fixture exception only applies to localhost. Never set that variable in production. Run `node profile-test.mjs`, `node mail-test.mjs` and `node files-test.mjs` in separate rate-limit windows. Use a fresh local persistence directory for each test suite to avoid sharing the daily registration budget. The isolated test checks registration, account separation, size restrictions, throttling, cache headers and rejection of backup operations. It never targets production.

Use `npx wrangler@4.176.0 deploy` on the correct Free account. Check /health after deployment. Keep the Worker origin, shard mapping, class, namespace and migration history stable. Both the storage lookup and password derivation depend on the exact origin. Never embed an operator token in a client. Set SYZWEFT_ACCOUNT_SERVER at compile time to select another host, or to an empty string for private invite mode. Linux also accepts a runtime override. Existing private-host backups remain separate.

### Android push

The optional Worker secret `FCM_SENDER` contains JSON with `client_email` and
`private_key` for the project's notification sender. Grant only
`cloudmessaging.messages.create`. Store the secret with Wrangler, keep keys
out of the repository and the APK, and rotate the key when needed. The Worker
uses an OAuth access token for the Firebase messaging scope.

A signed `/v1/mail/push` registration binds a previously registered mailbox
to an Android installation token and a receiving route. Bindings expire after
90 days without refresh. Invalidated tokens are removed on an unregistered
response. Successful queue inserts send a coalesced high-priority hint without
the packet body. The Worker accepts short-lived call envelopes at
`/v1/mail/ring` for the destination's registered route and passes them to FCM.
The Android app verifies the envelope signature before accepting it. Push
acceptance is never an acknowledgement for a chat message or file. Existing
offline delivery and expiry rules still apply.

For local tests, run Wrangler on port 8879 with `--var FCM_SENDER:disabled`
and use `TEST_PUSH=1 node mail-test.mjs`. This tests authorization and
registration without real push credentials. Live push requires a configured
Firebase project and a device with Google Play services.
