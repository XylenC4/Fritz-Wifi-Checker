# FRITZ!Box WiFi Checker (WLAN Test Bench)

> ## ⚠️ This app requires ROOT access
> It will **not work on a normal, unrooted Android device.**
> The app runs `su` (tested with **Magisk**) to pin the Wi-Fi connection to one band/BSSID
> (`cmd wifi connect-network … -b <bssid>`), forget/rejoin networks, and read link data with `iw`.
> On first start, grant the app root in Magisk. Without root, Connect and Start fail.

Android app (Kotlin, WebView + local web server) for testing the WLAN of FRITZ!Box routers, e.g. after a repair:

- **Live link data** under ping load: signal, bitrate, MCS/NSS, retries, packet loss – per band (2.4 / 5 GHz)
- **Box receive level per antenna chain**, read from the box's support data – shows a weak or dead chain
- **Box settings**: band steering on/off, fixed channel per band, reset to the original settings
- Saved boxes (WLAN key + box password stored only on the device), past runs, zoomable graphs

## Requirements

- **Rooted** Android device (Magisk `su`), Android 11 or newer (minSdk 30)
- Wi-Fi driver that works with `iw` (`iw dev wlan0 link`)
- The FRITZ!Box password (the app logs in to read support data and change WLAN settings)

### Tested boxes

| Box | FRITZ!OS | Verified |
|---|---|---|
| FRITZ!Box 7590 | 8.51, 8.21 | per-chain data and box settings |
| FRITZ!Box 7582 | 7.18 | per-chain data only |

Other models: the link measurement works, per-chain data and box settings most likely not.

## Install

Download `FritzWifiChecker-v1.0.0.apk` from the [Releases](../../releases) page, install it
(allow installs from unknown sources), open it and grant root in Magisk.
The APK is a debug-signed build.

## Build

```
echo "sdk.dir=/path/to/android/sdk" > local.properties
gradle assembleDebug        # Gradle 8.11, JDK 17
```

The UI lives in `app/src/main/assets/index.html`. See `DEVICE-NOTES.md` for notes on the test tablet.

## Disclaimer

Not affiliated with FRITZ! GmbH (formerly AVM GmbH). FRITZ! and FRITZ!Box are trademarks of FRITZ! GmbH. Changing box settings and Wi-Fi profiles
is at your own risk.
