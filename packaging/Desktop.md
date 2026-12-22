# Syzweft native previews

Extract the archive first. Keep one running copy per profile.

| System | Open | Default profile |
| --- | --- | --- |
| Windows x64 | Syzweft.exe | %LOCALAPPDATA%\Syzweft |
| macOS 14+ on Apple silicon | Syzweft.app | ~/Library/Application Support/Syzweft |
| Linux x86-64 | ./launch | $XDG_DATA_HOME/syzweft or ~/.local/share/syzweft |
| iOS 17+ Simulator on Apple silicon | Drag the extracted Syzweft.app to the running simulator | Application Support in the simulator container |

Windows runs a WinForms window with Edge WebView2. macOS uses SwiftUI and WebKit.
Both clients start a bundled Rust process on a random loopback port. Quitting the
app ends that process. Windows is unsigned. macOS is ad hoc signed without
notarization. OS policies can block these builds.

The Linux launcher uses Python 3 and a Chromium browser. Closing the window
keeps a receiver running for background delivery. Use **Lock** to stop previews.
For a terminal session use `./start-syzweft` and stop it with Ctrl+C. Install
Zenity or KDialog for file selection and notify-send for desktop alerts.

Sign in, then search for the exact username. Keep both devices online for
the first sync. Save an encrypted export before clearing the last device.
[Account service and retention](cloudflare/README.md) · [Android push build](../hardware/android/push/README.md)

## Building

Use [Native preview](../.github/workflows/desktop.yml) in GitHub Actions or
run the same steps on the target host. Windows requires .NET 8, 7-Zip,
MSVC build tools and Rust. Apple builds require Xcode and Rust with the
corresponding target installed. Use a clean checkout for each package.

The iOS app runs the Rust service in process. It uses the system file picker
for chat attachments and saves exports in Documents. Background push, CallKit
and archive import are not implemented on iOS. The simulator package cannot
run on an iPhone. To build for a device on a Mac, run the following from the
repository root in a fresh checkout.

```sh
export PLATFORM=iOS TARGET=aarch64-apple-ios
rustup target add "$TARGET" --toolchain stable
mkdir -p native
bash packaging/apple/ios-core.sh
cp "target/$TARGET/debug/libsyzweft.a" native/
bash packaging/apple/build.sh
```

Provision the bundle ID and sign the resulting app with your Apple development
team before testing on a device. The packaging script only applies an ad hoc
signature. No distribution credentials are included.
