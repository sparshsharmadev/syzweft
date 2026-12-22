use anyhow::Result;
use std::{path::PathBuf, process::Command};

#[derive(Clone, Copy, Default, serde::Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum FileCategory {
    Photo,
    Video,
    Audio,
    #[default]
    File,
}

impl FileCategory {
    // All filter strings are built from fixed categories, never from filenames.
    #[cfg(not(target_os = "macos"))]
    fn filters(self) -> (&'static str, &'static str) {
        match self {
            Self::Photo => ("Photos", "*.jpg *.jpeg *.png *.gif *.webp *.heic *.heif *.avif *.bmp *.tif *.tiff"),
            Self::Video => ("Videos", "*.mp4 *.mov *.m4v *.webm *.mkv *.avi *.3gp"),
            Self::Audio => ("Audio", "*.mp3 *.aac *.m4a *.wav *.ogg *.opus *.flac *.webm"),
            Self::File => ("All files", "*"),
        }
    }
}

#[cfg(not(any(windows, target_os = "macos")))]
pub fn pick_native_file(save: bool, name: &str, category: FileCategory) -> Result<Option<String>> {
    let (label, patterns) = category.filters();
    let filtered = !save && patterns != "*";
    let patterns = format!("{patterns} {}", patterns.to_ascii_uppercase());
    let mut zenity = Command::new("zenity");
    zenity.arg("--file-selection");
    if save {
        zenity.args(["--save", "--confirm-overwrite"]);
        if !name.is_empty() { zenity.arg(format!("--filename={name}")); }
    }
    if filtered {
        zenity.arg(format!("--file-filter={label} | {patterns}")).arg("--file-filter=All files | *");
    }
    if let Ok(out) = zenity.output() {
        if out.status.success() {
            let p = String::from_utf8_lossy(&out.stdout).trim().to_owned();
            return Ok((!p.is_empty()).then_some(p));
        }
        if out.status.code() == Some(1) {
            return Ok(None);
        }
    }
    let mut kdialog = Command::new("kdialog");
    kdialog.arg(if save {
        "--getsavefilename"
    } else {
        "--getopenfilename"
    });
    if save && !name.is_empty() { kdialog.arg(name); }
    if filtered {
        kdialog.arg(".").arg(format!("{label} ({patterns});;All files (*)"));
    }
    if let Ok(out) = kdialog.output() {
        if out.status.success() {
            let p = String::from_utf8_lossy(&out.stdout).trim().to_owned();
            return Ok((!p.is_empty()).then_some(p));
        }
        return Ok(None);
    }
    if let Ok(out) = Command::new("python3")
        .args(["-I", "-c", include_str!("chooser.py"), if save { "save" } else { "open" }, name])
        .arg(label)
        .arg(if filtered { patterns.as_str() } else { "" })
        .output()
    {
        if out.status.success() {
            let path = String::from_utf8(out.stdout)?;
            return Ok((!path.is_empty()).then_some(path));
        }
    }
    anyhow::bail!("Install Zenity, KDialog or Python with GTK 3 to choose files.")
}

#[cfg(not(any(windows, target_os = "macos")))]
pub fn open_window(url: &str) -> Result<()> {
    let app_flag = format!("--app={url}");
    for browser in [
        "brave-browser",
        "google-chrome",
        "chromium",
        "chromium-browser",
        "microsoft-edge",
    ] {
        if Command::new(browser).arg(&app_flag).spawn().is_ok() {
            return Ok(());
        }
    }
    Command::new("xdg-open").arg(url).spawn()?;
    Ok(())
}

pub fn default_state() -> PathBuf {
    #[cfg(windows)]
    if let Some(dir) = std::env::var_os("LOCALAPPDATA") {
        return PathBuf::from(dir).join("Syzweft");
    }
    #[cfg(target_os = "macos")]
    if let Some(dir) = std::env::var_os("HOME") {
        return PathBuf::from(dir).join("Library/Application Support/Syzweft");
    }
    PathBuf::from(".syzweft")
}

#[cfg(target_os = "macos")]
pub fn open_window(url: &str) -> Result<()> {
    for name in [
        "Google Chrome",
        "Brave Browser",
        "Microsoft Edge",
        "Chromium",
    ] {
        let exe = format!("/Applications/{name}.app/Contents/MacOS/{name}");
        if Command::new(exe)
            .arg(format!("--app={url}"))
            .spawn()
            .is_ok()
        {
            return Ok(());
        }
    }
    Command::new("/usr/bin/open").arg(url).spawn()?;
    Ok(())
}

#[cfg(windows)]
pub fn open_window(url: &str) -> Result<()> {
    for root in ["ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA"] {
        if let Some(dir) = std::env::var_os(root) {
            for exe in [
                "Microsoft/Edge/Application/msedge.exe",
                "Google/Chrome/Application/chrome.exe",
                "BraveSoftware/Brave-Browser/Application/brave.exe",
            ] {
                if Command::new(PathBuf::from(&dir).join(exe))
                    .arg(format!("--app={url}"))
                    .spawn()
                    .is_ok()
                {
                    return Ok(());
                }
            }
        }
    }
    Command::new("rundll32.exe")
        .args(["url.dll,FileProtocolHandler", url])
        .spawn()?;
    Ok(())
}

#[cfg(windows)]
fn powershell(script: &str) -> Command {
    use std::os::windows::process::CommandExt;
    let mut cmd = Command::new("powershell.exe");
    cmd.creation_flags(0x08000000).args([
        "-NoProfile",
        "-NonInteractive",
        "-STA",
        "-Command",
        script,
    ]);
    cmd
}

#[cfg(any(windows, target_os = "macos"))]
pub fn pick_native_file(save: bool, name: &str, category: FileCategory) -> Result<Option<String>> {
    #[cfg(windows)]
    let mut cmd = {
        let kind = if save {
            "SaveFileDialog"
        } else {
            "OpenFileDialog"
        };
        powershell(&format!(
            r#"
            $ErrorActionPreference='Stop'
            Add-Type -AssemblyName System.Windows.Forms
            $dialog=New-Object System.Windows.Forms.{kind}
            if ($env:SYZWEFT_FILTER) {{ $dialog.Filter=$env:SYZWEFT_FILTER }}
            if ($env:SYZWEFT_NAME) {{ $dialog.FileName=$env:SYZWEFT_NAME }}
            [Console]::OutputEncoding=[Text.UTF8Encoding]::new($false)
            if ($dialog.ShowDialog() -eq 'OK') {{ [Console]::Write($dialog.FileName) }}
        "#
        ))
    };
    #[cfg(target_os = "macos")]
    let mut cmd = {
        let choice = if save {
            "choose file name default name (system attribute \"SYZWEFT_NAME\")"
        } else {
            match category {
                FileCategory::Photo => r#"choose file of type {"public.image"}"#,
                FileCategory::Video => r#"choose file of type {"public.movie"}"#,
                FileCategory::Audio => r#"choose file of type {"public.audio"}"#,
                FileCategory::File => "choose file",
            }
        };
        let mut cmd = Command::new("/usr/bin/osascript");
        cmd.arg("-e").arg(format!(
            "try\nreturn POSIX path of ({choice})\non error number -128\nreturn \"\"\nend try"
        ));
        cmd
    };
    #[cfg(windows)]
    if !save {
        let (title, patterns) = category.filters();
        let list = patterns.replace(' ', ";");
        cmd.env("SYZWEFT_FILTER", format!("{title}|{list}|All files|*.*"));
    }
    cmd.env("SYZWEFT_NAME", name);
    let output = cmd.output()?;
    anyhow::ensure!(
        output.status.success(),
        "Could not open the system file chooser"
    );
    let path = String::from_utf8(output.stdout)?;
    let path = path.trim_end_matches(['\r', '\n']);
    Ok((!path.is_empty()).then(|| path.to_owned()))
}

// Pass preview text as data, never as a shell or script fragment.
pub fn notification(title: &str, body: &str, _call: bool, _replace: Option<u32>) -> Command {
    #[cfg(windows)]
    {
        let mut command = powershell(
            r#"
            Add-Type -AssemblyName System.Windows.Forms,System.Drawing
            $icon=New-Object System.Windows.Forms.NotifyIcon
            $icon.Icon=[Drawing.SystemIcons]::Information
            $icon.Visible=$true
            $icon.ShowBalloonTip(3000,$env:SYZWEFT_TITLE,$env:SYZWEFT_EVENT,'Info')
            Start-Sleep -Seconds 3
            $icon.Dispose()
        "#,
        );
        command.env("SYZWEFT_TITLE", title).env("SYZWEFT_EVENT", body);
        command
    }
    #[cfg(target_os = "macos")]
    {
        let mut command = Command::new("/usr/bin/osascript");
        command.args([
            "-e",
            "on run argv\ndisplay notification (item 1 of argv) with title (item 2 of argv)\nend run",
            "--", body, title,
        ]);
        command
    }
    #[cfg(not(any(windows, target_os = "macos")))]
    {
        let mut command = Command::new("notify-send");
        command.args(["--app-name=Syzweft", "-h", "string:desktop-entry:syzweft"]);
        if let Some(icon) = std::env::current_exe().ok()
            .map(|path| path.with_file_name("syzweft.png")).filter(|path| path.is_file()) {
            command.arg("--icon").arg(&icon);
            static HAS_APP_ICON: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
            if *HAS_APP_ICON.get_or_init(|| Command::new("notify-send").arg("--help").output()
                    .is_ok_and(|o| String::from_utf8_lossy(&o.stdout).contains("--app-icon"))) {
                command.arg("--app-icon").arg(icon);
            }
        }
        if _call {
            command.args(["--urgency=critical", "--expire-time=30000", "-h", "string:sound-name:phone-incoming-call"]);
        } else {
            command.args(["--urgency=normal", "-h", "string:sound-name:message-new-instant"]);
        }
        #[cfg(target_os = "linux")]
        if launcher().is_some() {
            if let Some(id) = _replace { command.arg(format!("--replace-id={id}")); }
            command.args(["--print-id", if _call { "--action=default=Open call" } else { "--action=default=Open chat" }]);
            if !_call { command.arg("--expire-time=60000"); }
        }
        let escaped = body.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;");
        command.args(["--", title, &escaped]);
        command
    }
}

#[cfg(target_os = "linux")]
pub fn launcher() -> Option<PathBuf> {
    std::env::current_exe().ok().map(|p| p.with_file_name("launch")).filter(|p| p.is_file())
}
