"""Render the verified 0.39 release files into the static downloads page."""
import hashlib
from pathlib import Path

dist = Path("target/dist")
repo = "https://github.com/sparshsharmadev/syzweft"
tag = "v0.39.0"
base = f"{repo}/releases/download/{tag}"
manifest = "Syzweft-0.39-SHA256SUMS.txt"
builds = [
    ("android", "Android", "arm64.apk", "APK · ARM64", "Download APK",
     "Android 12 or later. Open the test-signed APK with Android’s package installer. Allow notifications for messages and calls."),
    ("linux", "Linux", "Linux-x86_64.tar.gz", "TAR.GZ · x86-64", "Download for Linux",
     "Use glibc 2.39 or newer, Python 3 and Chrome, Chromium or Brave. Extract the folder and run <code>./launch</code>."),
    ("windows", "Windows", "Windows-x64.zip", "ZIP · x64", "Download for Windows",
     "Extract the full folder and open <code>Syzweft.exe</code>. Requires Edge WebView2. This experimental build is unsigned."),
    ("macos", "macOS", "macOS-arm64.zip", "ZIP · Apple silicon", "Download for Mac",
     "macOS 14 or later. Extract and open Syzweft.app. This experimental build is ad hoc signed. macOS may block it because it lacks notarization."),
    ("ios", "iOS Simulator", "iOS-Simulator-arm64.zip", "ZIP · Developer build", "Get simulator build",
     "For Xcode Simulator on Apple silicon. Extract and drag Syzweft.app onto an iOS 17 or later simulator. This build won’t install on an iPhone."),
]

cards = []
sums = []
for anchor, title, suffix, kind, action, description in builds:
    file = dist / ("Syzweft-0.39-Preview-" + suffix)
    if not file.exists():
        if anchor != "ios":
            raise SystemExit(f"Missing {file.name}")
        cards.append(f'''            <article class="release-card" id="ios">
              <span class="release-meta">Developer preview</span>
              <h2 class="heading-2xs">iOS</h2>
              <p>The iPhone app is in development. The Swift source and build instructions are available for developers with Xcode.</p>
              <div class="release-card-actions">
                <a class="ghost-link" href="{repo}/blob/{tag}/packaging/Desktop.md">Build instructions</a>
              </div>
            </article>''')
        continue
    with file.open("rb") as f:
        digest = hashlib.file_digest(f, "sha256").hexdigest()
    sums.append(f"{digest}  {file.name}\n")
    cards.append(f'''            <article class="release-card" id="{anchor}">
              <span class="release-meta">{kind} · {file.stat().st_size / 1048576:.1f} MiB</span>
              <h2 class="heading-2xs">{title}</h2>
              <p>{description}</p>
              <div class="release-hash-row">
                <code title="{digest}">SHA-256 {digest[:8]}…{digest[-8:]}</code>
                <button class="copy-link" type="button" aria-label="Copy {title} checksum" data-copy-value="{digest}">Copy</button>
              </div>
              <div class="release-card-actions">
                <a class="btn-pill" href="{base}/{file.name}">{action}</a>
              </div>
            </article>''')
cards.append(f'''            <article class="release-card" id="source">
              <span class="release-meta">Apache-2.0 · Rust</span>
              <h2 class="heading-2xs">Source code</h2>
              <p>Inspect the code behind this release, build the apps yourself or report an issue with your device and app version.</p>
              <div class="release-card-actions">
                <a class="btn-pill" href="{repo}/tree/{tag}">View on GitHub</a>
                <a class="ghost-link" href="{repo}/issues">Report a bug</a>
              </div>
            </article>''')
page = Path("website/downloads.html")
html = page.read_text()
html = html[:html.index("    <main>")] + f'''    <main>
      <section class="section-void">
        <div class="container">
          <span class="kicker-amber">v0.39 · Public preview</span>
          <h1 class="heading-sm">Download Syzweft</h1>
          <p class="body-mist">Try it on Android or Linux. Windows and Mac are experimental. iOS is in development.</p>
          <div class="release-grid">
{chr(10).join(cards)}
          </div>
          <p class="release-note">This preview uses a shared service with limited capacity. Keep your password and passkey safe. Export an encrypted backup before you uninstall or clear app data.</p>
          <div class="cta-row">
            <a class="ghost-link" href="docs.html#quickstart">Get started</a>
            <a class="ghost-link" href="{base}/{manifest}">SHA-256 checksums</a>
            <a class="ghost-link" href="{repo}/releases/tag/{tag}">Release notes</a>
          </div>
        </div>
      </section>
    </main>

''' + html[html.index("    <footer"):]
page.write_text(html)
(dist / manifest).write_text("".join(sums))
