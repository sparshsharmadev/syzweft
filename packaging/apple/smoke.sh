#!/bin/bash
set -eu
# Only launch a freshly installed package on a disposable CI simulator.
test "$GITHUB_ACTIONS" = true
udid=$(xcrun simctl list devices available --json | python3 -c '
import json,sys
runtimes=json.load(sys.stdin)["devices"]
print(next(d["udid"] for k in sorted(runtimes) if ".iOS-" in k and int(k.split(".iOS-")[1].split("-")[0]) >= 17
           for d in runtimes[k] if d["name"].startswith("iPhone") and d["state"]=="Shutdown"))')
xcrun simctl boot "$udid"
trap 'xcrun simctl shutdown "$udid"' EXIT
# Some simulator runtimes take minutes to finish system setup. Wait for the installer instead.
for i in {1..20}; do
    if xcrun simctl install "$udid" stage/Syzweft.app; then break; fi
    sleep 5
done
xcrun simctl launch "$udid" dev.syzweft.ios
sleep 20
xcrun simctl io "$udid" screenshot first-launch.png
xcrun simctl terminate "$udid" dev.syzweft.ios
