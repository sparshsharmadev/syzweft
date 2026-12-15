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
cp LICENSE packaging/Desktop.md packaging/linux/{start-syzweft,README.md} "$stage/$name/"
for bin in syzweft syzweft-desktop; do
    strip -o "$stage/$name/$bin" "target/$profile/$bin"
done
chmod +x "$stage/$name"/{start-syzweft,syzweft,syzweft-desktop}
"$stage/$name/start-syzweft" --help >/dev/null
tar -C "$stage" -czf "target/dist/$name.tar.gz" "$name"
