# CMF Photo Stream companion

An Android app that streams a photo to the **Photo Stream** watch app over the existing Nothing X
bond: pick a watch, pick a photo, watch it appear on the wrist. It is the phone half of the
bitmap-asset and streaming work in the cmf-watch-sdk fork (branch `codex/bitmap-assets`).

## The two halves

| Side | Where | What it is |
|---|---|---|
| Watch app | `projects/cmf-watch-sdk/sdk/examples/bitmap-stream` | Waits for messages, draws each chunk straight into the framebuffer, centred on the round panel |
| Phone app | this folder | Picks a photo, fits it inside the 466 px disc, converts to RGB565 and streams it in 120-byte chunks |

When the watch app graduates into `apps/` (after the SDK fork merges and the pin moves), this
project becomes `projects/custom-apps/photo-stream/` with a `watch-app` junction; until then it is
a standalone companion like `projects/wp2app-installer`.

## How it works

1. `connectGatt` to the already-bonded watch (a second client; Nothing X keeps working, no popup).
2. Read channel key K over the shell service (`AT GETSECRET`) and encrypt every frame with K —
   the same GATT/crypto layer as `projects/wp2app-installer`, reused file-for-file.
3. `PING` reports the running app; the send refuses unless an app runs (open `bitmap-stream`
   first).
4. Each chunk is one `MSG` (`0x90A5`) frame, `[0xFF, chunk]`, acknowledged before the next one
   (the watch inbox is four messages deep). Protocol: `docs/bitmap-assets.md` in the SDK fork —
   `START` / `DATA` (offset + up to 120 payload bytes) / `DONE`, RGB565 little endian.

Photos are fitted to at most **300×300 px** so the whole image lies inside the visible disc
(radius 233); alpha is flattened onto black; a 4000×3000 photo becomes about 752 messages.

## Build

JDK 17+ and the Android SDK (platform 35), then from this folder:

```bash
gradlew.bat testDebugUnitTest assembleDebug
```

Install `app/build/outputs/apk/debug/app-debug.apk` on the phone. On first launch allow the
Bluetooth permission.

## Test the whole loop

1. Watch: patched firmware + App Loader, `bitmap-stream` installed and **open** (it shows
   "send an image").
2. Phone: choose the watch (bonded through Nothing X), choose a photo, **Send to watch**.
3. The watch fills in progressively and shows "done".

On the emulator the same protocol is exercised with the PC sender instead:
`uv run python -m wp2apps.stream photo.png --hci-port <port> --channel-key`.

## Status and limits (temporary protocol)

- No CRC per chunk, no resume, no compression: fine over an acknowledged BLE link, not a
  shipping protocol yet (see `docs/bitmap-assets.md`, "Streaming images from the phone").
- Comfortable range up to about 128×128 px (274 messages); 300×300 is about 752 messages and
  takes a few seconds over K.
- The watch app must stay open and awake; `PAUSED` refuses messages (status 9) until RESUME.

## License

MIT, like the rest of this workspace. The GATT and crypto layer is copied from the WP2 App
Installer (MIT).
