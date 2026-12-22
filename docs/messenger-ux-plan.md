# Syzweft messenger UX plan

**Design review · Baseline `5b0fb7a` · Android and desktop**

## Preview implementation

The current preview supersedes the wine and crimson comparison below. Desktop and Android use the original white wordmark and constellation S on pure black. Graphite controls, pale blue actions and slate blue outgoing messages separate content from navigation. Both clients bundle Inter and respect reduced motion. The compact conversation has one call chooser. The inbox and rail give way to a single pane through 800 px. Select a queued clock to see delivery details, retry or cancel.

Incoming photos and videos wait for a tap unless already stored locally. Android users can save an encrypted snapshot from Settings → Back up chats. See [backup and restore](android-backups.md).

Run `node tests/layout.cjs` with Playwright and `CHROMIUM` set to a browser executable. Set `SYZWEFT_LAYOUT_DIR` to capture the inbox, reply, settings and nine window sizes. The fixture uses invented contacts, a fixed clock and intercepted responses. Use `SYZWEFT_PROFILE=debug node tests/desktop.cjs` after a debug build for real local pairing and media tests.


## Original design brief

Start with one everyday task. Find an unread conversation, catch up, reply while the other device is unavailable, and see what happened when it reconnects. Someone using Syzweft for the first time should know who they are talking to, whether their message got through, and whether they need to act.

## What the current UI gets in the way of

I rendered the current desktop HTML, CSS and JS in headless Brave with synthetic contacts and messages at five window widths. I reviewed the native Android layouts in source. The compact browser view is a separate interface from Android. Live delivery and native layouts still need device testing.

| Finding | Why it matters | Source |
| --- | --- | --- |
| At 721 px, the 72 px rail and 332 px inbox leave 317 px for the thread. At 720 px it switches to one pane. | Making the window one pixel wider can cost the conversation over half its width. | [Desktop layout](../ui/desktop.css#L504) and [breakpoint](../ui/desktop.css#L2243) |
| At 320 px, “Ananya Mukherjee” gets 71 px and renders as “Anany…”. The secondary line also truncates. Five navigation actions sit under the composer. | The recipient is hard to identify even though navigation is always visible. | [Desktop header](../ui/desktop.html#L113) |
| In a standard Android direct chat, four 48 dp controls, a 42 dp security control, an avatar and padding leave about 54 dp for text at 360 dp. | The same crowding risk exists on Android. Verify the estimate on a device with normal and large type. | [Native header](../hardware/android/ConversationView.java#L154) |
| A queued message immediately gains Resend and Cancel on both clients. The desktop clock explains itself via tooltip or accessible label. The engine retries automatically. | A normal delay can look like a failure. Repeated buttons move the conversation as delivery changes. | [Desktop](../ui/desktop.html#L1768), [Android](../hardware/android/ThreadAdapter.java#L834), [retry loop](../src/chat.rs#L2295) |
| None of the 258 CSS variable references in the two desktop stylesheets match names defined in the token file. For example, outgoing bubbles use `--crimson` with a fallback while the palette defines `--syz-accent`. | Changing the central palette can leave the rendered app unchanged. The 11 px incoming timestamp already measures only 3.25∶1 against its bubble. | [Tokens](../ui/tokens.css), [chat](../ui/desktop.css#L1217), [media](../ui/media.css) |

## First review — three views of the same conversation

Keep the black canvas, constellation mark and deep crimson identity for this round. Use the current native Android and desktop stacks. The proposed visual change is to let the people and their words carry the most weight. Make the review with synthetic data, matching names, time, message order and scroll position across versions.

1. **Inbox.** Make the name and latest message the two strongest lines. Align the time and unread count to the right. Use the selected row background, bold name and count to distinguish selection from unread. Keep search and one New action. Give Calls one destination. Move routine route information into connection details, with a visible warning when a user needs to act.
2. **Open chat.** Lead with the recipient. On narrow screens use Back, avatar and name, one Call control with voice and video choices, and More. Open identity and connection details from the profile with a labeled security affordance. Replace “Click for profile” with useful context only when there is something to say. Keep the compact bottom bar on top-level screens. Give the conversation the full height when open.
3. **Reply with keyboard open.** Show a quote, a two-line draft, and a queued message above the keyboard. Align the empty placeholder with Attach and Mic. Swap Mic for Send in the same slot. Preserve the draft, selected reply and scroll position when leaving and returning to this chat. A new message must leave someone reading history in place.

**Visual choice to compare.** Render the same thread twice. In A, keep full crimson outgoing bubbles. In B, use a dark wine tint for outgoing bubbles and concentrate strong crimson on Send, unread badges and the selected action. Prefer B if it makes a long exchange easier to scan while outgoing messages remain obvious. Keep the layout identical so this comparison answers one question. Show short replies, a paragraph, a voice note and a file together. Use one timestamp line per short same-sender run where practical, with individual details still accessible. Keep delivery exceptions visible per message.

**Stop for visual review before applying a direction app-wide.** Supply the three views side by side with the baseline and a short interaction recording of reply → queue → delivery. Record the chosen version, any rejected choices and the reference images in the repo. Future changes should identify the issue they solve and update only affected examples.

## Delivery language

| Actual state | What someone should see | Action |
| --- | --- | --- |
| Message accepted locally, awaiting delivery | Clock and “Queued” with “Will send when the other device is reachable” available on tap | Retry automatically. Keep Cancel and manual retry in message actions where supported. |
| Delivery acknowledged | Compact checks with “Delivered” available in details | Show Read only when a receipt exists and privacy settings permit it. |
| Part of a group reached | “Delivered to 2 of 5” in details and a distinct partial indicator | Preserve the existing limits on cancellation after partial delivery. |
| Self-chat | “Saved on this device” | No remote delivery controls. |
| File offered | “Offered” until the transfer state confirms more | Show progress and cancellation during transfer. Offer Retry on a reported failure. |
| Local send rejected | A plain explanation beside the composer and the unsent text intact | Fix the input or try again. Never mark the message queued before acceptance. |

Network mode, the other device's reachability and message delivery are different facts. A green connection dot cannot establish all three. Keep technical route and identity information accessible without making it the headline.

## Implementation order after review

| Order | Work | Exit check |
| --- | --- | --- |
| 1. Capture the baseline | Add repeatable test fixtures for empty, crowded, offline and media-heavy chats. Capture Android before touching the layouts. Extend [desktop tests](../tests/e2e/lib/r1_audit.cjs) and [Android checks](../tests/e2e/android_device_e2e.py). | Reproduce the narrow header, the 720/721 jump and queued controls. A screenshot must show the intended state before it counts. |
| 2. Repair shared styling | Map desktop fallbacks to the actual token names. Separate accent fills, readable text, focus, error and muted metadata. Match the roles in [SyzweftDesign](../hardware/android/SyzweftDesign.java). | Changing one test token updates chat and media controls. Check small text at 4.5∶1 or higher and all interactive controls for visible focus. |
| 3. Build inbox and navigation | Update the desktop shell and [HomeController](../hardware/android/HomeController.java). Collapse the rail or switch to a single pane when the thread would fall below a proposed 420 px. Keep keyboard shortcuts and a clear return path. | Test 320, 390, 720, 721, 900 and 1280 px, plus the new breakpoint ±1 px. Resize without losing a draft or changing the active chat. |
| 4. Build the conversation | Update desktop rendering, [ConversationView](../hardware/android/ConversationView.java), [ThreadAdapter](../hardware/android/ThreadAdapter.java) and [MessageComposerView](../hardware/android/MessageComposerView.java). Implement the reviewed header, bubble grouping, composer and delivery states. | Exercise two real test profiles in both directions. Queue while unreachable, restart, reconnect and verify one copy arrives. Confirm cancel, reply, receipts off, group and self-chat behavior. |
| 5. Apply the proven patterns | Simplify setup and unlock, hide main navigation while locked, and offer “Invite someone” and “I have an invite” on the empty inbox. Then cover QR/link pairing, groups, attachments, calls, profiles, privacy and settings. | From a clean test profile, pair two devices and send the first message. Recheck voice recording, file recovery, call controls, lock, block, report and delete. |

## What counts as finished

- **Use the product.** Ask three people unfamiliar with the build to open an unread conversation, reply offline, explain whether the message arrived, and find the recipient's details. Record their first wrong turns. Revise if anyone reads “Queued” as a failure or delivery confirmation.
- **Check the hard cases.** Exercise long names, emoji, mixed scripts, long filenames, rapid incoming messages, keyboard open, large text, reduced motion, keyboard-only desktop use and Android TalkBack. Aim for 48 dp Android touch areas. Verify on narrow and typical Android widths and a physical phone.
- **Keep the evidence.** Each UI change should include matched before/after screenshots and a short recording for changed gestures, focus or scrolling. Keep the current functional and dark-theme tests. Add assertions for title space, readable contrast, composer visibility and stable scroll position. Never regenerate reference images just to make a test pass.
- **Protect scope.** Keep the Rust transport, storage, identity and delivery guarantees intact. Record any missing backend state before proposing new status labels. Treat a framework migration or a new theme as a separate decision.
