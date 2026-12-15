use anyhow::Result;
use std::{path::PathBuf, process::Command};
#[cfg(not(any(windows, target_os = "macos")))]
pub fn pick_native_file(save: bool, name: &str) -> Result<Option<String>> {
    let mut zenity = Command::new("zenity");
    zenity.arg("--file-selection");
    if save {
        zenity.args(["--save", "--confirm-overwrite"]);
        if !name.is_empty() { zenity.arg(format!("--filename={name}")); }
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
    if let Ok(out) = kdialog.output() {
        if out.status.success() {
            let p = String::from_utf8_lossy(&out.stdout).trim().to_owned();
            return Ok((!p.is_empty()).then_some(p));
        }
        return Ok(None);
    }
    if let Ok(out) = Command::new("python3")
        .args(["-I", "-c", include_str!("chooser.py"), if save { "save" } else { "open" }, name])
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
pub fn pick_native_file(save: bool, name: &str) -> Result<Option<String>> {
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
            "choose file"
        };
        let mut cmd = Command::new("/usr/bin/osascript");
        cmd.arg("-e").arg(format!(
            "try\nreturn POSIX path of ({choice})\non error number -128\nreturn \"\"\nend try"
        ));
        cmd
    };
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

// Only fixed event labels reach the OS, never message content or contact names.
pub fn notification(body: &'static str) -> Command {
    #[cfg(windows)]
    {
        let mut command = powershell(
            r#"
            Add-Type -AssemblyName System.Windows.Forms,System.Drawing
            $icon=New-Object System.Windows.Forms.NotifyIcon
            $icon.Icon=[Drawing.SystemIcons]::Information
            $icon.Visible=$true
            $icon.ShowBalloonTip(3000,'Syzweft',$env:SYZWEFT_EVENT,'Info')
            Start-Sleep -Seconds 3
            $icon.Dispose()
        "#,
        );
        command.env("SYZWEFT_EVENT", body);
        command
    }
    #[cfg(target_os = "macos")]
    {
        let mut command = Command::new("/usr/bin/osascript");
        command.args([
            "-e",
            "on run argv\ndisplay notification (item 1 of argv) with title \"Syzweft\"\nend run",
            body,
        ]);
        command
    }
    #[cfg(not(any(windows, target_os = "macos")))]
    {
        let mut command = Command::new("notify-send");
        command.args(["--app-name=Syzweft", "Syzweft", body]);
        command
    }
}
