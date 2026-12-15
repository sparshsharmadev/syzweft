# Syzweft for Linux

Run `./start-syzweft` from the extracted folder. The launcher opens a local
browser window and saves encrypted device data under `$XDG_DATA_HOME/syzweft`
or `~/.local/share/syzweft`.

This preview needs x86-64 Linux with glibc 2.39 or newer. A Chromium-family
browser is recommended for calls. Install Zenity or KDialog for file selection
and `notify-send` for desktop alerts.

Use `./start-syzweft --state /path/to/existing/state` for an existing profile,
or `--no-open` to print the local URL without starting a browser.

The `syzweft` executable in this folder is the standalone file-transfer CLI.
Run `./syzweft --help` for its commands. This is an Apache-2.0 preview.
