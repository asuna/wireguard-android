# Android GUI for [WireGuard](https://www.wireguard.com/)

**[Download from the Play Store](https://play.google.com/store/apps/details?id=com.wireguard.android)**

This is an Android GUI for [WireGuard](https://www.wireguard.com/). It [opportunistically uses the kernel implementation](https://git.zx2c4.com/android_kernel_wireguard/about/), and falls back to using the non-root [userspace implementation](https://git.zx2c4.com/wireguard-go/about/).

## Additional Features

This fork adds new features on top of the original WireGuard Android app.

### WiFi Auto-Toggle

Automatically turn WireGuard tunnels **OFF** when connecting to a trusted WiFi network, and **back ON** when leaving it.

**How it works**

When you enable WiFi Auto-Toggle and set a trusted SSID (e.g., your home or office network), the app monitors your WiFi connection in the background. Upon connecting to the trusted network, all active WireGuard tunnels are gracefully shut down. When you disconnect from that network (walk away, switch to mobile data, or turn off WiFi), the app restores the previously running tunnels automatically.

The app uses a two-layer detection system:
1. **Primary**: `ConnectivityManager.NetworkCallback` — listens for WiFi network availability and capability changes via the Android system
2. **Fallback**: `BroadcastReceiver` — catches `NETWORK_STATE_CHANGED` and `WIFI_STATE_CHANGED` broadcasts when the primary callback is suppressed by aggressive battery optimization or OEM restrictions

**SSID Detection**

Reading the WiFi SSID on modern Android requires the Location permission. The app uses a three-method fallback chain to maximize compatibility:
1. `NetworkCapabilities.transportInfo` (Android 10+ — blocked when a VPN tunnel is active because the transport info becomes `VpnTransportInfo` instead of `WifiInfo`)
2. `WifiManager.connectionInfo` (deprecated but still functional on most devices)
3. `WifiManager.getScanResults()` (fallback for restrictive OEM ROMs such as ColorOS/Oppo that block the first two methods)

**Configuration**

1. Open **Settings** in the WireGuard app
2. Toggle **WiFi Auto-Toggle** ON
3. Enter the exact SSID of your trusted WiFi network (case-insensitive, quotes are optional)

**Required Permissions**

- `ACCESS_NETWORK_STATE` — monitor network connectivity
- `ACCESS_WIFI_STATE` — read WiFi state and scan results
- `ACCESS_FINE_LOCATION` (Android 10+) — required by Android to read the WiFi SSID
- `ACCESS_COARSE_LOCATION` — additional fallback for scan results
- `ACCESS_BACKGROUND_LOCATION` (Android 10+) — required to read WiFi SSID when the app is not in the foreground

**Notes**

- When a WireGuard tunnel is currently UP, the active network transport is reported as VPN, which blocks method 1. Methods 2 and 3 are used as fallback in this scenario.
- The app remembers which tunnels were running before disconnecting them. If no tunnels were active when you connected to the trusted WiFi, nothing is restored upon leaving.
- A periodic polling fallback (every 5 seconds) is included for restrictive OEM ROMs that suppress system callbacks and block SSID reading in the background.

**ColorOS / Oppo / Realme Restrictions**

ColorOS aggressively blocks WiFi SSID reading for background apps regardless of permissions. To make WiFi Auto-Toggle work reliably on these devices:

1. Grant **"Allow all the time"** location permission (not just "While using the app")
2. Disable **battery optimization** for WireGuard in system settings (set to "Don't optimize" or "No restrictions")
3. Some builds may still require manually opening the app occasionally to refresh the WiFi state

## Building

```
$ git clone --recurse-submodules https://git.zx2c4.com/wireguard-android
$ cd wireguard-android
$ ./gradlew assembleRelease
```

macOS users may need [flock(1)](https://github.com/discoteq/flock).

## Embedding

The tunnel library is [on Maven Central](https://search.maven.org/artifact/com.wireguard.android/tunnel), alongside [extensive class library documentation](https://javadoc.io/doc/com.wireguard.android/tunnel).

```
implementation 'com.wireguard.android:tunnel:$wireguardTunnelVersion'
```

The library makes use of Java 8 features, so be sure to support those in your gradle configuration with [desugaring](https://developer.android.com/studio/write/java8-support#library-desugaring):

```
compileOptions {
    sourceCompatibility JavaVersion.VERSION_17
    targetCompatibility JavaVersion.VERSION_17
    coreLibraryDesugaringEnabled = true
}
dependencies {
    coreLibraryDesugaring "com.android.tools:desugar_jdk_libs:2.0.3"
}
```

## Translating

Please help us translate the app into several languages on [our translation platform](https://crowdin.com/project/WireGuard).
