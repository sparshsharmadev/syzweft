#!/bin/bash
set -eu
# Only launch a freshly installed package on a disposable CI simulator.
test "$GITHUB_ACTIONS" = true
udid=$(xcrun simctl list devices available --json | python3 -c '
import json,sys
runtimes=json.load(sys.stdin)["devices"]
print(next(d["udid"] for k in sorted(runtimes,reverse=True) if ".iOS-" in k
           for d in runtimes[k] if d["name"].startswith("iPhone") and d["state"]=="Shutdown"))')
xcrun simctl boot "$udid"
trap 'xcrun simctl shutdown "$udid"' EXIT
xcrun simctl bootstatus "$udid"
xcrun simctl install "$udid" stage/Syzweft.app
xcrun simctl launch "$udid" dev.syzweft.ios
sleep 10
xcrun simctl io "$udid" screenshot first-launch.png
xcrun simctl terminate "$udid" dev.syzweft.ios
