#!/bin/sh
# zero_dash dev: keep the bridge (and with it Dash on the phone) running. If either dies, start
# it again; browsers reconnect on their own (client.js). Extra arguments go to bridge.js.
#   ./run_dash.sh --serial <phone serial> --fwdoffset 1000 \
#       --adb <path to adb.exe> --adbport 5038
cd "$(dirname "$0")"
while :; do
  # 120 parked (2026-10-26): 60 until it runs stable (was --hz 120 --fps 120)
  node bridge.js --dash --hz 60 --fps 60 "$@"   # bitrate: the encoder's max unless the client asks for less
  echo "[run_dash] bridge exited ($?), restarting in 2 s"
  sleep 2
done
