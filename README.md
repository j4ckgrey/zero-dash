# Zero Dash

**An open car screen without Google or Apple.**

Phone projection in cars is controlled by two companies: Android Auto and CarPlay are licensed to car makers, they
decide which apps may run in the car, and older cars are left out. Zero Dash is an independent alternative: **any
Android phone drives any car screen**, using only public Android interfaces and its own open protocol. No Android
Auto on the phone, no certificates from certified head units.

> Status: **working prototype** (2026). The phone side composes the car screen and streams it to a browser or to an
> Android head unit; touches go back. Setup still needs `adb` from a PC; a mode without developer options is planned.

## How it works

```
 phone                                                     car screen
 ┌──────────────────────────────────────────┐              ┌───────────────────────────┐
 │ car-capable apps on hidden virtual        │   H.264 +    │ head unit app, browser    │
 │ displays (maps, music, …)                 │   audio  ──▶ │ (WebCodecs), later a      │
 │ + our widgets, music panel, app drawer    │              │ Linux board               │
 │ → composed in OpenGL into ONE video       │ ◀── touches  │ decodes + sends touches   │
 └──────────────────────────────────────────┘              └───────────────────────────┘
```

- **The phone is the server, the screen is only a client.** The receiver decodes one video and sends touches back,
  so a cheap head unit, an old tablet or a browser is enough.
- **Only apps that declare car support** are offered (`server/apps/`).
- **Music** comes from the apps' public media library service; **messages** (planned) from notification access with
  direct reply, so every messenger works without changes.

## Parts

| Folder | What |
|---|---|
| `server/dash/` | **Dash**, the phone-side compositor (runs with shell rights on top of scrcpy's server classes): hidden screens per app, GL composition into one encoder at the client's size, our UI, touch routing. |
| `server/apps/` | The car-app list: apps that declare car support, by kind. |
| `server/scrcpy-patches/` | Our patch on scrcpy v5.0.1 (virtual-display refresh rate, live resize with dpi, keep-awake). |
| `phone_app/` | Phone app: reads media sessions, calendar, weather, contacts for Dash; the car dashboard designer. |
| `car_app/` | Receiver app for Android head units. |
| `client/` | Browser receiver (WebCodecs): one video, touches back. |
| `bridge/` | Dev tool: starts Dash on the phone over adb and serves the video to the browser client. |
| `docs/PROTOCOL.md` | The wire format today and the plan for the open protocol. |

## Try it (developers)

Needs the Android SDK (platform 36, build-tools 36.0.0), a JDK and Node.

    server/fetch_scrcpy.sh                      # scrcpy v5.0.1 + our patch
    (cd server/scrcpy-src/server && ANDROID_HOME=~/Android/Sdk ANDROID_PLATFORM=36 ANDROID_BUILD_TOOLS=36.0.0 \
        BUILD_DIR=/tmp/scrcpy-build ./build_without_gradle.sh) && cp /tmp/scrcpy-build/scrcpy-server server/car_link-server.jar
    server/build_apps.sh                        # Dash + app list → server/car_link-apps.dex
    phone_app/build.sh && adb install -r phone_app/zero_dash.apk
    (cd bridge && npm install)
    bridge/run_dash.sh --serial <phone serial>  # then open http://localhost:8080 and tap to connect

The build scripts sign with your own key (`STORE_FILE`, `KEY_ALIAS`, `STORE_PASSWORD`); no keys are in this repo.

## Roadmap

1. Public repository, documented open protocol, contribution guide.
2. Two setup modes, both without a PC: **developer mode** (wireless debugging paired in the app; apps on hidden
   screens, the phone can sleep) and **standard mode** for everyone (Android's screen cast, touch through an
   accessibility service, black-screen toggle on the phone). Head-unit and browser receivers.
3. Music from any media app, messages read aloud with voice reply, internet radio.
4. Self-hostable maps service (OpenStreetMap + Overture data, vector tiles, Valhalla routing, Photon search) as Docker images.
5. Navigation app with voice guidance and offline regions.
6. Linux receiver image for small boards (e.g. Raspberry Pi Zero 2 W), self-hosting guide, release 1.0.

## Licence

Apache-2.0 (see `LICENSE`). Based on [scrcpy](https://github.com/Genymobile/scrcpy) (Apache-2.0, patched here).
Manrope font: SIL OFL 1.1 (`server/fonts/OFL.txt`).
