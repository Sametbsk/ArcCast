# ArcCast

Minimal, rootless Android Auto video and stream player.

ArcCast renders directly onto Android Auto's car display using a private `VirtualDisplay` + `Presentation` — requiring **no root**, **no `AccessibilityService`**, **no `MediaProjection`**, and **no overlay permission**, so playback continues even when your phone screen is turned off.

## Screenshots

<p align="center">
  <img src="docs/screenshots/car-playback.jpg" width="680" alt="ArcCast playing video on Android Auto" />
  <br />
  <sub><em>Android Auto car display</em></sub>
</p>

<table align="center">
  <tr>
    <td align="center">
      <img src="docs/screenshots/phone-cast.png" width="260" alt="ArcCast playback controller" />
      <br />
      <sub>Playback controller</sub>
    </td>
    <td align="center">
      <img src="docs/screenshots/phone-live-tv.png" width="260" alt="ArcCast Live TV M3U importer" />
      <br />
      <sub>Live TV (M3U)</sub>
    </td>
  </tr>
</table>

## Download & Install

1. Download the latest APK from [GitHub Releases](https://github.com/Sametbsk/ArcCast/releases/latest) (Android 10+).
2. Install the APK on your phone and connect to Android Auto.

### Recommended: Install via UnknownAuto (No Root / No PC)

[UnknownAuto](https://github.com/GitMag/UnknownAuto) is a free, open-source tool that installs APKs with Google Play attribution directly on your phone (Android 11+):

1. Download the latest ArcCast APK from [GitHub Releases](https://github.com/Sametbsk/ArcCast/releases/latest) (Android 10+).
2. Download and install [UnknownAuto](https://github.com/GitMag/UnknownAuto/releases/latest).
3. Set up and start [Shizuku](https://shizuku.rikka.app/) via **Wireless debugging** (or use root if your device is rooted). See [UnknownAuto's Shizuku setup guide](https://github.com/GitMag/UnknownAuto#set-up-shizuku-once) for step-by-step instructions.
4. Open **UnknownAuto**, tap **Load APK or XAPK…**, select the ArcCast APK, and tap **Install**.
5. Confirm the system install prompt and verify that UnknownAuto shows **✔ Android Auto will accept it**.

> **Note on Updating:** If you installed ArcCast with UnknownAuto, installing updates through the standard Android package installer (including the in-app updater) resets the Google Play attribution and may hide ArcCast from Android Auto. To update safely, download the new APK from [GitHub Releases](https://github.com/Sametbsk/ArcCast/releases/latest) and install it over the existing app using **UnknownAuto** (your settings and data are preserved).

<details>
<summary><strong>If ArcCast still does not appear in Android Auto (Enable Unknown sources)</strong></summary>

1. Open **Settings** on your phone and search for **Android Auto** (or go to *Connected devices → Connection preferences → Android Auto*).
2. Scroll to the bottom and tap **Version** **10 times** until a dialog asks to enable developer settings, then tap **OK**.
3. Tap the **⋮** menu in the top-right corner and open **Developer settings**.
4. Turn on **Unknown sources**, then reconnect Android Auto.

</details>

## Features

- **Universal Web Video Casting:** Share links from video apps or browsers for clean fullscreen playback on your car display.
- **Silent Share:** Keep using your current app while the shared video opens on the car display in the background.
- **One-Tap Clipboard Casting:** Send copied links via the Quick Settings tile or the active playback notification.
- **Local Video & Bring-Your-Own Live TV:** Play local videos or import your own M3U/M3U8 playlist links or files with favorites and search.
- **In-App Updates:** Optional automatic update checks with one-tap download and install from GitHub Releases.

## Disclaimer

- **No built-in broadcast streams are included.** ArcCast does not host, bundle, or distribute any TV channels, IPTV lists, or copyrighted media. Users are solely responsible for their own local files, links, or M3U playlists.
- Drive safely and follow local traffic laws. Use video playback only when parked or by passengers.

<details>
<summary><strong>Build from Source</strong></summary>

Requires JDK 17 and Android SDK (API 36):

```bash
./gradlew assembleDebug
./gradlew assembleRelease
```

</details>

## License

Licensed under the [MIT License](LICENSE).
