#!/bin/sh
# zero_dash: get scrcpy v5.0.1 (Apache-2.0) into server/scrcpy-src and apply our patches
# (scrcpy-patches/: vd_refresh_rate, flex_dp_height, resize + dpi (control msg 30), keep_awake).
# The repo keeps only the patch; build_apps.sh and BUILD.md expect scrcpy-src/ to exist.
set -e
cd "$(dirname "$0")"
if [ -d scrcpy-src ]; then echo "scrcpy-src exists already"; exit 0; fi
git clone -q --depth 1 --branch v5.0.1 https://github.com/Genymobile/scrcpy.git scrcpy-src
(cd scrcpy-src && git apply ../scrcpy-patches/car_link-scrcpy-v5.0.1.patch)
echo "scrcpy-src: v5.0.1 + zero_dash patches"
