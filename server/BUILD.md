# car_link-server.jar

scrcpy v5.0.1 server (Apache-2.0) + one car_link patch: option `vd_refresh_rate=<hz>`
asks Android 14+ for that refresh rate when the new virtual display is created
(`VirtualDisplayConfig.Builder.setRequestedRefreshRate`). Stock virtual displays run at 60 Hz.

Patched files in `scrcpy-src/server/src/main/java/com/genymobile/scrcpy/`:
`Options.java`, `Server.java`, `wrappers/DisplayManager.java` (look for "car_link").

Get the scrcpy tree (the repo keeps only our patch, `scrcpy-patches/car_link-scrcpy-v5.0.1.patch`):

    ./fetch_scrcpy.sh

Rebuild:

    cd scrcpy-src/server
    ANDROID_HOME=~/Android/Sdk ANDROID_PLATFORM=36 ANDROID_BUILD_TOOLS=36.0.0 \
        BUILD_DIR=/tmp/scrcpy-build ./build_without_gradle.sh
    cp /tmp/scrcpy-build/scrcpy-server ../../car_link-server.jar

Patch `keep_awake=true` (2026-10-25, the glasses' phone windows; KeepAwake.java, Options.java, Server.java): the phone's
power while windows are open, given to the ONE server that lives that long (the audio server). Whole-phone SCREEN_DIM wake
lock; locked = display 0 DARKENED (SurfaceControl.setDisplayBrightness -1, re-applied every 500 ms), never powered off —
with display 0's power mode OFF the new displays stop drawing (measured). Power pressed: lock screen 10 s, then dark again;
unlocked: hands off; at exit, still locked: KEYCODE_SLEEP. ⛔ A per-display wake lock (newWakeLock(level, tag, displayId))
did not help: the display stays in power group 0 on HyperOS / Android 17. ⛔ KeyguardManager / PowerManager.isInteractive
throw "ApplicationSharedMemory not initialized" in app_process on Android 17 — binders directly.

Also patched (2026-10-25): `flex_dp_height`, and control message 30 = resize + dpi (ControlMessage, ControlMessageReader,
Controller, NewDisplayCapture). Dash + Apps (the phone-side compositor and app list) build with `./build_apps.sh`.
Patch 2026-10-26 (the phone asleep at 60, zero_dash HANDOFF_2026-10-26 §10): on the virtual device (`vdm=`) the new display gets
NO requested refresh rate (`vd_refresh_rate` ignored there: SurfaceFlinger composites it only on ticks in phase with that rate,
and the screen-off ~62.5 Hz timer drifts against the 120 grid), and `Device.startApp` lifts the started app's frame-rate
throttle with SurfaceFlinger backdoor 1039 (uid, 1000 Hz) + a detached watcher that clears it (0) when the server process is
gone. Glasses' phone windows (p0_phone.sh pushes this jar as zero_phone.jar) and Dash both get it from here.
