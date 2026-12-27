# HideNav

Hide the gesture navigation pill on your Pixel without root. Swipe gestures still work,
and you keep Circle to Search.

| Pill shown | Pill hidden |
| :---: | :---: |
| <img src="docs/screenshots/pill-shown.png" width="360" alt="White gesture pill below the Pixel Launcher search bar"> | <img src="docs/screenshots/pill-hidden.png" width="360" alt="The same home screen with the pill hidden"> |

## Get started

You'll need a Pixel running Android 12 or newer with gesture navigation enabled.
Tested on a Pixel 9 with Android 17 and Pixel Launcher.

1. Start [Shizuku](https://github.com/RikkaApps/Shizuku) or a compatible fork like [Porter](https://github.com/d4rken-org/porter).
2. Install [HideNav](https://github.com/draumaz/hidenav/releases/latest) and open it.
3. Tap **Permission needed** to allow Shizuku access, then turn on **Hide navigation pill**.

If Shizuku stops, the pill comes back. Start Shizuku again after a reboot and
HideNav will reapply your settings.

<p align="center">
  <img src="docs/screenshots/app.png" width="300" alt="HideNav settings with Hide navigation pill and Keep Circle to Search enabled">
</p>

## Options

- **Show outside apps** keeps the pill visible on the home screen, in Recents and
  on the lock screen. It fades out when you open an app.
- **Keep Circle to Search** lets you press and hold where the pill used to be.
  It takes a touch longer than usual.

## Caveats

- Some apps still leave a gap at the bottom when the pill is hidden.
- With **Keep Circle to Search** on, an invisible overlay can catch long presses
  and drags at the bottom center of the screen, even in fullscreen games.
- If **Show outside apps** stops working, reopen HideNav.

## Build from source

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## License

[GPL-3.0-or-later](LICENSE)
