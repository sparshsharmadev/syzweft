# Syzweft desktop preview

Extract the archive first. Keep one running copy per profile.

| System | Open | Default profile |
| --- | --- | --- |
| Windows | syzweft-desktop.exe | %LOCALAPPDATA%\Syzweft |
| macOS | Syzweft.app | ~/Library/Application Support/Syzweft |
| Linux | ./start-syzweft | $XDG_DATA_HOME/syzweft or ~/.local/share/syzweft |

A local process serves the interface on a random loopback port. It opens a
Chromium app window where available, or your default browser. Keep the process
running for delivery. Closing the window alone can leave chats unlocked.
Use **Lock** before closing. To stop the process, use Ctrl+C in its terminal
or quit syzweft-desktop in the system process manager.

Use **Invite someone** to share a single-use link privately. Your contact can
select **I have a link** and paste it. Stay online until pairing finishes.
Press Ctrl+K or Command+K to search chats. Shift+Enter adds a line.
Drafts stay in memory until you lock or reload.

The default connection may use Iroh's shared public relay. Choose **Connection
settings** during setup to use direct connections only or your own HTTPS relay.
Linux uses Zenity or KDialog and notify-send. Windows uses Windows PowerShell
and Windows Forms. macOS uses AppleScript. OS policies can block alerts or
dialogs. The Windows preview is unsigned. The macOS app is ad hoc signed
without notarization. Either OS may restrict launching these builds.
