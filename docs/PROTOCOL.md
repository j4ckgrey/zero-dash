# Zero Dash protocol — draft

Goal: a small, documented, open protocol between a **sender** (the phone) and a **receiver** (any car screen), so
anyone can write a receiver for a new device without Google's or Apple's protocols.

## Today (prototype)

The prototype uses a WebSocket between the receiver and the dev bridge (later: the phone itself). It reuses scrcpy's
control messages and adds a thin framing.

**Receiver → sender, JSON (text frames)**

- `{"type":"fit","sizes":[…]}` — the pixels the receiver really shows, so the sender resizes the virtual display to match.
- `{"type":"startApp","pane":<n>,"name":"<package>"}` — open a car app.

**Sender → receiver, media (binary frames)**

```
[kind u8][pane u8][flags u8][pts u64 big-endian][payload]
kind:  1 = video (H.264 Annex B), otherwise audio
flags: bit 0 = codec config, bit 1 = key frame
```

**Receiver → sender, input (binary frames)**

```
[pane u8][scrcpy control message]
```

Touch events are scrcpy's `TYPE_INJECT_TOUCH_EVENT` (32 bytes: action, pointer id, position, screen size,
pressure); keys are `TYPE_INJECT_KEYCODE`. Positions are in video pixels; the screen size must match the video.

Over Wi-Fi, video frames can also go over UDP (bridge `--udp`) so one lost packet doesn't stall the stream.

## Planned v1

- One versioned handshake: receiver announces screen size, density, refresh rate, codecs (H.264, H.265), audio
  formats and input types (touch, rotary knob, steering-wheel keys).
- Own input messages instead of scrcpy's, including steering-wheel keys and a "driving" flag.
- Session security: pairing once with a code shown on the car screen, then an encrypted connection.
- Transports: Wi-Fi (phone hotspot or car Wi-Fi), USB, and plain TCP for development.
- Separate channels for navigation hints (next turn, distance) so tiny receivers without video (e.g. an ESP32 with a
  small display) can show turn-by-turn and now-playing.
