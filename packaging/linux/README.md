# Syzweft for Linux

Run `./launch` from the extracted folder for background alerts. It requires Python 3 and keeps one signed-in receiver running when you close the window. Click a notification to reopen the conversation. Lock Syzweft before closing to stop receiving chat previews. Logging out of Linux or stopping the receiver ends background delivery. Run `./start-syzweft` for a standalone session. The launcher opens a local
browser window and saves encrypted device data under `$XDG_DATA_HOME/syzweft`
or `~/.local/share/syzweft`.

This preview needs x86-64 Linux with glibc 2.39 or newer. A Chromium-family
browser is recommended for calls. Install Zenity or KDialog for file selection
and `notify-send` for desktop alerts.

Use `./start-syzweft --state /path/to/existing/state` for an existing profile,
or `--no-open` to print the local URL without starting a browser.

The `syzweft` executable in this folder is the standalone file-transfer CLI.
Run `./syzweft --help` for its commands. This is an Apache-2.0 preview.

### Fedora GNOME with Brave

From the extracted app directory run `./register-gnome` once. It installs a
Syzweft launcher matching Brave’s Wayland window ID and keeps the position
of an existing Syzweft favorite. Close older windows and reopen from the dock.
The dedicated browser profile may request camera and microphone access again.
The Rust service uses the same encrypted chat storage.
