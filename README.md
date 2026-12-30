# AD-Mirror

Lightweight, ultra-low-latency Android internal audio & optional display mirroring over LAN using **Shizuku** (`dev.rikka.shizuku`).

## Features

- **Privileged Internal Audio Capture (48 kHz, 16-bit Stereo PCM):** Runs inside a Shizuku `UserService` using privileged `AudioPolicy` loopback (with `REMOTE_SUBMIX` fallback) — no MediaProjection dialog and supports apps that normally block audio recording.
- **Optional Hardware Video Streaming (OFF by default):** Uses Shizuku virtual display (`DisplayManager` / `SurfaceControl`, with optional `MediaProjection` fallback) and hardware `MediaCodec` encoders. Dynamically detects supported device hardware encoders (`H.264`, `H.265`, `VP9`, `AV1`), with configurable resolution (`480p`, `720p`, `1080p`, `Native`, or custom max dimension), bitrate (`1–20 Mbps`), and FPS (`30 / 60`). Completely stopped when video is OFF for zero video CPU/battery overhead.
- **Embedded HTTP/WS (`:8080`) & Optional Self-Signed HTTPS/WSS (`:8443`) Server:** Single-port HTTP+WebSocket multiplexing so accepting the self-signed cert on `:8443` immediately unlocks `AudioWorklet` and `WebCodecs` video on LAN IPs. Plain `http://<phone-ip>:8080` works immediately for audio using an automatic `AudioBufferSourceNode` ring-buffer fallback.
- **Near-Zero Idle Battery Drain:** Runs in a `ForegroundService` with a persistent LAN URL notification and one-tap **Stop** action. Acquires `PARTIAL_WAKE_LOCK` and `WIFI_MODE_FULL_LOW_LATENCY` **only while at least one WebSocket client is connected** and releases locks + capture immediately when the last client disconnects. Includes a one-tap Doze whitelist toggle via Shizuku (`dumpsys deviceidle whitelist`).

## Requirements

- Android 11+ (`minSdk = 30`, `targetSdk = 35`, `arm64-v8a`)
- [Shizuku](https://shizuku.rikka.app/) running (Wireless Debugging or Root)

## Installation

Download the latest signed `AD-Mirror-v*-arm64-v8a.apk` from the [Releases](../../releases) page.
Every CI release increments `versionCode` automatically for seamless in-place upgrades.

## Usage

1. Start **Shizuku** on your Android device.
2. Open **AD-Mirror** and tap **Grant** to authorize Shizuku.
3. (Optional) Toggle **Whitelist from Doze** and/or **Enable Self-Signed HTTPS / WSS (:8443)**.
4. Tap **Start Server** and open `http://<phone-ip>:8080` (or `https://<phone-ip>:8443` for `WebCodecs` video & `AudioWorklet`) in any desktop/tablet browser on the same network.
