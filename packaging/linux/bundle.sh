#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
profile=${1:-release}
case "$profile" in
    debug|release) ;;
    *) echo "Expected debug or release" >&2; exit 1 ;;
esac
name="Syzweft-Linux-$(uname -m)"
mkdir -p target/dist
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
mkdir "$stage/$name"
cp LICENSE ui/Inter-OFL.txt website/assets/favicon.svg packaging/Desktop.md packaging/linux/{launch,start-syzweft,register-gnome,enable-backup-host,README.md} docs/account-backups.md "$stage/$name/"
cp hardware/android/res/drawable-nodpi/syzweft_notification.png "$stage/$name/syzweft.png"
chmod +x "$stage/$name/launch"
for bin in syzweft syzweft-desktop syzweft-backup; do
    strip -o "$stage/$name/$bin" "target/$profile/$bin"
done
chmod +x "$stage/$name"/{start-syzweft,enable-backup-host,syzweft,syzweft-desktop,syzweft-backup}
"$stage/$name/start-syzweft" --help >/dev/null
tar -C "$stage" -czf "target/dist/$name.tar.gz" "$name"
