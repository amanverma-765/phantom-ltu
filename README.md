<p align="center">
  <img src=".github/banner.jpg" width="100%" alt="PhantomLTU Banner" />
</p>

<p align="center">
  <p align="center">
    Patch any app or split APK bundle to simulate realistic GPS coordinates, bypass integrity &amp; anti-tamper checks, and test location-aware flows with a single tap.
  </p>
</p>

<p align="center">
  <a href="https://github.com/ahamviraj/phantom-ltu/releases/latest">
    <img alt="Latest Release" src="https://img.shields.io/github/v/release/ahamviraj/phantom-ltu?style=for-the-badge&logo=github&color=6750A4" />
  </a>
  <a href="https://github.com/ahamviraj/phantom-ltu/actions/workflows/build.yml">
    <img alt="Build Status" src="https://img.shields.io/github/actions/workflow/status/ahamviraj/phantom-ltu/build.yml?branch=phantom&style=for-the-badge&logo=githubactions&logoColor=white" />
  </a>
  <a href="https://github.com/ahamviraj/phantom-ltu/stargazers">
    <img alt="GitHub Stars" src="https://img.shields.io/github/stars/ahamviraj/phantom-ltu?style=for-the-badge&logo=github&color=FFD54F" />
  </a>
  <a href="LICENSE">
    <img alt="License" src="https://img.shields.io/github/license/ahamviraj/phantom-ltu?style=for-the-badge&color=00897B" />
  </a>
</p>

<p align="center">
  <img alt="Min SDK" src="https://img.shields.io/badge/Min%20SDK-28%20(Android%209)-blue?style=flat-square&logo=android&logoColor=white" />
  <img alt="Target SDK" src="https://img.shields.io/badge/Target%20SDK-36-blue?style=flat-square&logo=android&logoColor=white" />
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-2.3.0-7F52FF?style=flat-square&logo=kotlin&logoColor=white" />
  <img alt="Jetpack Compose" src="https://img.shields.io/badge/Jetpack%20Compose-Material%203-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white" />
  <img alt="Flutter Ready" src="https://img.shields.io/badge/Flutter%20Apps-Supported-02569B?style=flat-square&logo=flutter&logoColor=white" />
  <img alt="Native C++23" src="https://img.shields.io/badge/Native-C%2B%2B23%20%2F%20NDK%2029-00599C?style=flat-square&logo=cplusplus&logoColor=white" />
</p>

---

## Features

- **Patch & Spoof (Java, Kotlin & Flutter)** — Select any installed app (including split APK bundles), patch it with runtime location & bridge hooks, and assign custom GPS coordinates per app.
- **Flutter Platform-Channel Bridge (`FlutterBridgeHook`)** — Hooks `MethodChannel`, `BasicMessageChannel`, and `EventChannel` (capturing channel names dynamically at registration time, even when obfuscated) to rewrite `geolocator`, `location`, and custom Dart location responses and streams.
- **Multi-Layer Anti-Detection & Integrity Bypasses** — Built-in bypasses for **Talsec / freeRASP**, **`app_security`** & `SecurityActivityService`, **Play Integrity** (`passthrough` / `cache` / `inject` modes via `libflutter.so` `SSL_write`/`SSL_read`), **PairIP / Poshan**, signature checks (`v2 + v3` + `libc` `stat`/`open`/`openat`/`svc`), `/proc/self/maps` filtering, stack trace scrubbing, and manager package hiding.
- **Realistic Location Kinematics** — Derives walking-pace `speed` and `bearing` from consecutive fixes (never emitting `0.0` on moving fixes), anchors `elapsedRealtimeNanos` monotonically to real boot time, and keeps horizontal accuracy, vertical accuracy, and GNSS satellite extras mutually consistent.
- **Split APK & Android 14+ Packaging** — Patches `base.apk` + every split in one pass with identical filenames and order using a single key, zipaligns then signs with `ApkSigner` (`v2 + v3` verified), preserves manifest `minSdk`/`targetSdk`/`versionCode`/`versionName`/permissions, stores `.so` native libraries uncompressed and 16 KiB-aligned, and generates `adb install-multiple` scripts (`install.sh` / `install.bat`).
- **Interactive Map Picker & Saved Places** — Full-screen Leaflet.js map with Google Maps tiles, satellite/street toggle, search by address/coordinates/Google Maps URL, automatic elevation lookup (Open-Meteo), and per-app Room persistence.
- **Material You Expressive UI** — Dynamic color theming, seed color picker, and light/dark/system modes.

## Screenshots

<p align="center">
  <img src=".github/screenshots/01-home.jpg" width="24%" />
  <img src=".github/screenshots/02-select-app.jpg" width="24%" />
  <img src=".github/screenshots/03-ready-to-patch.jpg" width="24%" />
  <img src=".github/screenshots/04-patching.jpg" width="24%" />
</p>
<p align="center">
  <img src=".github/screenshots/05-patch-complete.jpg" width="24%" />
  <img src=".github/screenshots/06-map-picker.jpg" width="24%" />
  <img src=".github/screenshots/07-saved-places.jpg" width="24%" />
  <img src=".github/screenshots/08-settings.jpg" width="24%" />
</p>

## How It Works

PhantomLTU uses LSPatch technology to inject a bootstrap loader and runtime hooks into target APKs without root:

```
 ┌─────────────┐     ┌─────────────┐     ┌─────────────┐     ┌─────────────┐
 │  1. Select  │────>│  2. Patch   │────>│ 3. Install  │────>│  4. Spoof   │
 │             │     │             │     │             │     │             │
 │ Pick an app │     │ Inject hook │     │ Zipaligned  │     │ Assign any  │
 │ or split    │     │ loader +    │     │ v2+v3 APK   │     │ saved place │
 │ APK bundle  │     │ native libs │     │ on device   │     │ to the app  │
 └─────────────┘     └─────────────┘     └─────────────┘     └─────────────┘
```

### Runtime Interception Matrix

| Layer | Targets & Mechanisms |
| :--- | :--- |
| **Android Location** | `LocationManager` (`getLastKnownLocation`, `getCurrentLocation`, `requestLocationUpdates`), `FusedLocationProviderClient` (`Task`, `LocationResult`, `LocationCallback`), `Location` getters + consistent `SpoofedFix` kinematics |
| **Flutter Bridge** | `MethodChannel`, `BasicMessageChannel`, `EventChannel` (`StreamHandler` / `EventSink`) with dynamic channel-name capture and `geolocator` / `location` payload rewriting |
| **GNSS, Wi-Fi & Cell** | `GnssStatus` constellation (8–13 satellites, SNR), `WifiManager.getScanResults()` cleared, `WifiInfo.getBSSID()` masked deterministically, `TelephonyManager` cell info & callbacks cleared |
| **Talsec / freeRASP** | `talsec` / `free_rasp` / `flutter_free_rasp` channel payloads cleaned + native `ThreatCallback`, `ThreatListener`, and `Talsec.start` hooks (preserving `preventScreenshot`) |
| **`app_security` & Integrity** | `app_security` channel spoofing (original cert digest, real package, `com.android.vending`, persistent synthetic device ID), `SecurityActivityService` HTTP body sanitization, and `IntegrityHook` (`libflutter.so` `SSL_write`/`SSL_read` rewriter) |
| **Signature & Hiding** | `SigBypass` (`GET_SIGNATURES`, `GET_SIGNING_CERTIFICATES`, `SigningInfo`, `libc` `stat`/`open`/`openat` at every level + arm64 `svc`), `InstallerBypass` (`InstallSourceInfo`, `PackageInstaller.SessionInfo`), `StackScrubber`, `maps_filter.cpp` (`/proc/*/maps`), `appComponentFactory` hiding, `PackageFilter` (`Build.TAGS` → `release-keys`) |

## Architecture

Clean Architecture with MVVM (`presentation` → `domain` → `data`):

```
┌─────────────────────────────────────────────────────────────┐
│                    Presentation Layer                       │
│   Screens (Compose)   │   ViewModels (Logic)   │  UiState   │
├─────────────────────────────────────────────────────────────┤
│                      Domain Layer                           │
│   Models (Domain)     │   Repositories         │  Errors    │
├─────────────────────────────────────────────────────────────┤
│                       Data Layer                            │
│   DataSources (Local) │   DTOs (Transfer)      │  Mappers   │
└─────────────────────────────────────────────────────────────┘
```

### Modules

| Module | Type | Purpose |
| :--- | :--- | :--- |
| `app` | Android App | Compose UI, ViewModels, Koin DI, Room DB, Leaflet Map Picker, `ManagerService` IPC |
| `patcher` | Pure JVM | APK & split-bundle patching engine (`PhantomPatcher`), zipalign + `ApkSigner` (`v2+v3`) + `ApkVerifier` |
| `meta-loader` | Android Lib | Stub `AppComponentFactory` injected into patched APKs |
| `patch-loader` | Android Lib | Runtime hooks (Kotlin + C++23 JNI/Dobby/LSPlant) for location, Flutter bridge, and anti-detection |
| `shared/java` | Pure JVM | Shared constants, IPC keys (`ConfigKeys`), `PatchConfig`, bundle helpers |
| `shared/android` | Android Lib | Android-specific module loading utilities |
| `core` | Android Lib | LSPosed core method hooking framework |
| `apkzlib` | Java Lib | Google's APK manipulation & alignment library |

## Tech Stack

| Category | Technology | Version |
| :--- | :--- | :--- |
| Language | Kotlin | 2.3.0 |
| UI | Jetpack Compose | BOM 2025.12.01 |
| Design | Material 3 Expressive | Dynamic theming |
| Navigation | Navigation3 | 1.1.0-alpha01 |
| DI | Koin | 4.2.0 |
| Database | Room | 2.8.4 |
| Networking | Ktor | 3.3.3 |
| Maps | Leaflet.js + Google Maps tiles | 1.9.4 |
| Image Loading | Coil | 3.3.0 |
| Logging | Kermit | 2.0.8 |
| Serialization | kotlinx-serialization | 1.9.0 |
| Native | C++23 / CMake | NDK 29.0.13113456 |

## Building

### Requirements
- **JDK 21**
- **Android SDK 36** & **NDK 29.0.13113456**

### Setup & Commands

```bash
# 1. Initialize submodules & publish local libxposed artifacts
./setup.sh        # Linux / macOS
setup.bat         # Windows

# 2. Build & Test
./gradlew assembleDebug       # Debug APK
./gradlew assembleRelease     # Release APK
./gradlew buildDebug          # Build + copy to out/debug/
./gradlew buildRelease        # Build + copy to out/release/
./gradlew test                # Unit tests
```

### Compatibility

| Property | Value |
| :--- | :--- |
| Min SDK | 28 (Android 9.0 Pie) |
| Target SDK | 36 (tested on Android 14+) |
| ABIs | `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` |

## Credits

PhantomLTU is built on the shoulders of several amazing open-source projects:

| Project | Description |
| :--- | :--- |
| [LSPosed](https://github.com/JingMatrix/LSPosed) | Xposed framework — core method & native hooking engine |
| [LSPatch](https://github.com/JingMatrix/LSPatch) | Rootless Xposed framework — APK-level module injection |
| [libxposed](https://github.com/libxposed/api) | Modern Xposed API interfaces |
| [Rikka](https://github.com/RikkaApps) | Suite of Android developer libraries |
| [apkzlib](https://android.googlesource.com/platform/tools/apkzlib/) | Google's APK manipulation library |
| [Leaflet](https://leafletjs.com/) | Interactive map rendering |

## Disclaimer

This application is provided strictly for **educational, software testing, and application development purposes only**.

1. **Intended Use** — Designed exclusively for developers and testers who need to simulate GPS coordinates for testing location-based features in their own applications.
2. **Prohibited Activities** — You shall NOT use this application to falsify attendance/work verification systems, deceive any person or organization, violate any law, circumvent third-party security measures, or engage in fraud.
3. **No Warranty & Liability** — Provided "AS IS" without warranty of any kind. You are solely responsible for your use of this application.

## License

This project is licensed under the [GNU Affero General Public License v3.0](LICENSE).
