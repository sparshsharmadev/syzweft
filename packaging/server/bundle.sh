#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
case "${1:-release}" in debug|release) profile=${1:-release} ;; *) exit 2 ;; esac
dest="target/dist/Syzweft-Accounts-$(uname -m)"
mkdir -p "$dest"
strip -o "$dest/syzweft-backup" "target/$profile/syzweft-backup"
cp packaging/server/{install.sh,syzweft-accounts.service} docs/account-backups.md LICENSE "$dest/"
tar -czf "$dest.tar.gz" -C target/dist "${dest##*/}"
