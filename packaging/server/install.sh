#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
[[ $(id -u) == 0 ]] || { echo 'Install as root on the chosen Linux host.' >&2; exit 1; }
test -x ./syzweft-backup
install -d /usr/local/libexec
install -m755 ./syzweft-backup /usr/local/libexec/syzweft-backup.new
mv /usr/local/libexec/syzweft-backup.new /usr/local/libexec/syzweft-backup
install -m644 syzweft-accounts.service /etc/systemd/system/
systemctl daemon-reload
systemctl enable syzweft-accounts.service
systemctl restart syzweft-accounts.service
for i in {1..50}; do
  if systemctl is-active --quiet syzweft-accounts.service && [[ -s /var/lib/syzweft-accounts/address ]]; then
    printf 'Public service ID  %s\n' "$(cat /var/lib/syzweft-accounts/address)"
    exit 0
  fi
  sleep .2
done
systemctl status syzweft-accounts.service
exit 1
