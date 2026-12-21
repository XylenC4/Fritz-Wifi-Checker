# FRITZ!Box WiFi Checker (WLAN Test Bench)

Android app (Kotlin, WebView + local web server) for testing the WLAN of AVM FRITZ!Box routers from a rooted tablet:
live link data (signal, bitrate, MCS) under ping load, the box's receive level per antenna chain (from its support data),
and box settings (band steering, channel).

Tested with FRITZ!Box 7590 (FRITZ!OS 8.51, 8.21) and 7582 (7.18, per-chain data only).

## Requirements
- Rooted Android device (Magisk `su`), Android 11+ (minSdk 30)
- Android SDK; create `local.properties` with `sdk.dir=/path/to/sdk`

## Build
```
gradle assembleDebug
```
The UI lives in `app/src/main/assets/index.html`. See `DEVICE-NOTES.md` for notes on the test tablet.
