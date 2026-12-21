# Tablet facts (gathered 2026-12-02)
- Lenovo Tab M10 Plus (3rd Gen) TB128FU, LineageOS 24.0 UNOFFICIAL, Android 17 / SDK 37, arm64-v8a
- Root: Magisk (com.topjohnwu.magisk), `su` at /debug_ramdisk/su → app must get Magisk grant once. `adb root` also works.
- Wi-Fi: qcacld (icnss), driver 5.2.022.12A, FW 3.2.4.0.1005.0, iface wlan0, phy0. 1x1 (HT MCS 0-7, VHT NSS 1).
  No TX-power control (iw reports txpower 0.00 dBm, no set_wiphy).
- Tools on device: /system/bin/iw, ip, ping (iputils, root may use -A / -i <0.2), toybox.
- `iw dev wlan0 link` → freq, signal, tx/rx bitrate incl. VHT-MCS/NSS/80MHz.
- `iw dev wlan0 station dump` → station is listed under the tablet's own MAC (qcacld quirk); signal avg `[-41, -96]`
  (2nd chain unused, 1x1); tx retries / tx failed OK; rx/tx byte counters unreliable.
- Ping summary format: "876 packets transmitted, 876 received, 0% packet loss" / "rtt min/avg/max/mdev = a/b/c/d ms".
- Band pinning works: `cmd wifi connect-network "<ssid>" wpa2 <psk> -b <bssid> -r none` (-r none = factory MAC 02:00:00:00:00:01).
- Tested on the 7582: 2.4 GHz ch 11 −47 dBm MCS 7 72 Mbit/s; 5 GHz ch 56 −42 dBm VHT-MCS 9 433 Mbit/s; ping load 0 % loss.
- Tablet IP from the box: DHCP 192.168.178.x; box at 192.168.178.1 directly over WLAN.
