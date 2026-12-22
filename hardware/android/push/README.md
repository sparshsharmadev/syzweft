# Android preview with push

Use the Syzweft Firebase Android client for `dev.syzweft.preview`. Download
the Firebase client configuration to `target/syz-android.json`. Only the
Worker uses server credentials. See [Worker setup](../../../packaging/cloudflare/README.md).

From the repository root with JDK 17, Gradle 9.4.1, Android platform 36 and
build tools 37.0.0 installed, build the current arm64 JNI library first.
Use the original preview test keystore to preserve existing installs.

```bash
export SYZWEFT_FIREBASE_CONFIG="$PWD/target/syz-android.json"
export SYZWEFT_PREVIEW_KEY="$PWD/target/preview-android/test-apk.jks"
bash hardware/android/push/build.sh target/push-apk target/preview-android/libsyzweft.so
adb install -r target/push-apk/syzweft-debug.apk
```

Use an output directory under target. This script signs a development
preview. The separate `hardware/android/build.sh` produces the standalone
variant without the Firebase SDK.

Verify with two test accounts. Unlock the phone, check the background
delivery status, and exchange contacts while both devices are online. Remove
the phone task from Recents, wait for the receiver to stop and turn the
screen off. From the other device, send a message and start a call. Check
that Android posts notifications for both, that the call alert clears on
hang-up, and that the message is available on unlock.

For lock-screen regression checks, allow full-screen calls in Background
delivery and grant microphone and camera access during a foreground call
first. With App lock off, repeat the test with the screen asleep and then
with the task removed. Accept a voice call, verify that the caller receives
the join, and hang up. Decline a video call and verify that the caller sees
the leave and that the notification does not ring again. Verify that Android
still requires unlocking to see conversations. Repeat with App lock on and
check that a cold start requires authentication. Also check a muted contact.
An injected inbox hint tests notification handling only. Test actual Firebase
delivery separately with two hosted accounts.
