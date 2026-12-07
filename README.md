# Pixel Nav

An experimental Android 16 Pixel-style 3-button navigation bar for ColorOS 16 phones (built for and tested on a Realme 14 5G, RMX5070), with a locked bootloader and no root.

- Replaces ColorOS's outline `◁ ▢ ≡` buttons with Pixel Android 16 solid geometric `◀ ● ■` icons, wide-oval `KeyButtonRipple`, press scale, and haptics.
- Automatically adapts icon colour between light and dark backgrounds in real time across apps, wallpapers, overlays, and the app drawer.
- Smoothly tilts Back (`◀ → ▼`) when the keyboard is open and shows the Pixel keyboard-switcher button on the right.
- Integrates with Pixel Recents (including double-press quick switch) and long-press Home for Gemini / Google Assistant.
- Hides automatically in fullscreen / immersive apps and on the lock screen, and moves to the side edge in landscape.

## Screenshots

| Home (dark) | Settings (light) | Keyboard & IME switcher | Pixel Recents |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/home-dark.png" width="200" alt="Pixel Nav on dark home wallpaper"> | <img src="docs/screenshots/settings-light.png" width="200" alt="Pixel Nav on light Settings screen"> | <img src="docs/screenshots/keyboard-ime.png" width="200" alt="Back rotated down and IME switcher visible"> | <img src="docs/screenshots/recents.png" width="200" alt="Pixel Nav with Pixel Recents open"> |

| Long-press Home (Assistant) | Fullscreen (auto-hidden) | App settings | Landscape |
|:---:|:---:|:---:|:---:|
| <img src="docs/screenshots/assist.png" width="200" alt="Long-press Home launching Gemini / Assistant"> | <img src="docs/screenshots/fullscreen-hidden.png" width="200" alt="Overlay hidden in fullscreen"> | <img src="docs/screenshots/app-settings.png" width="200" alt="Pixel Nav setup and switches"> | <img src="docs/screenshots/landscape.png" width="260" alt="Vertical Pixel Nav bar in landscape"> |

## How it works

- **Hides ColorOS buttons safely:** calls `IStatusBarService.disable(DISABLE_HOME | DISABLE_BACK | DISABLE_RECENT, token, "com.android.shell")` (`0x01600000`) through Shizuku using its own binder token. It combines cleanly with other disable records (such as Pixel Shade's `DISABLE_EXPAND` `0x00010000`) and auto-clears immediately if Pixel Nav stops, crashes, or is uninstalled.
- **Pixel overlay:** draws the buttons in a `TYPE_ACCESSIBILITY_OVERLAY` window sized and positioned from `WindowMetrics` insets in portrait (`ROTATION_0` / `180`) and landscape (`ROTATION_90` / `270`).
- **Fast adaptive light/dark tinting:** runs a Shizuku `UserService` (`SamplingService`) that combines:
  - Passive `CompositionSamplingListener` (with `PixelNavBar`'s `SurfaceControl` as `stopLayer`, so ripples and animations never stall SurfaceFlinger) for 0% idle CPU.
  - Short active bursts of tiny `32×4` `IWindowManager.captureDisplay` crops triggered on nav taps, window changes, and outside touches (`FLAG_WATCH_OUTSIDE_TOUCH`) so app switches, overlays, and the app drawer adapt in ~30–60 ms instead of waiting on `RegionSamplingThread`'s 200 ms settle debounce.
  - Automatic `AccessibilityService.takeScreenshot` fallback if the Shizuku sampler isn't available.
- **Actions:**
  - **Back (`◀` / `▼`):** `GLOBAL_ACTION_BACK`. Because ColorOS ignores `DISABLE_BACK` while the keyboard is open, Pixel Nav draws a small sampled-colour circular mask directly behind `▼` only while the IME is visible and clears it immediately on Home/Recents/Back taps.
  - **Home (`●`):** `GLOBAL_ACTION_HOME` + `ACTION_CLOSE_SYSTEM_DIALOGS`. Long-press injects `KEYCODE_ASSIST` via `IInputManager.injectInputEvent` to launch Gemini / Google Assistant without a chooser.
  - **Recents (`■`):** launches `app.pixelrecents/.RecentsActivity` as `com.android.shell` with `makeCustomTaskAnimation`; double-pressing quick-switches via `IActivityTaskManager.startActivityFromRecents`.
  - **IME switcher:** opens the system keyboard picker via `IInputMethodManager.onImeSwitchButtonClickFromSystem`.

## Requirements

- Android 15 or newer (built for ColorOS 16 / Realme UI 7 in 3-button navigation mode).
- [Shizuku](https://shizuku.rikka.app/) running.

## Setup

1. Build and install the APK (`./gradlew assembleDebug`), then open **Pixel Nav**.
2. Tap **Grant Shizuku access**.
3. Tap **Enable accessibility service via Shizuku** (safely appends `app.pixelnav/app.pixelnav.NavService` to `enabled_accessibility_services` without disturbing other services), or enable **Pixel Nav** manually in **Settings → Accessibility**.

## Turning it off

- Toggle **Use Pixel navigation bar** off in the app — ColorOS's buttons return immediately.
- Or disable **Pixel Nav** in Accessibility settings, force-stop, or uninstall the app (the `IStatusBarService` binder token dies and ColorOS restores its buttons automatically).

## Known limits

- Requires Shizuku to hide the ColorOS buttons, run fast `captureDisplay`/SurfaceFlinger luma sampling, inject `KEYCODE_ASSIST`, and use custom Recents task transitions.
- `IVoiceInteractionManagerService.showSessionForActiveService` requires `ACCESS_VOICE_INTERACTION_SERVICE` (denied to shell), so long-press Home uses `KEYCODE_ASSIST` (launches Gemini / Assistant rather than Pixel's private Circle to Search trigger).
- Rapid in-window fades (such as swiping the app drawer) have a ~30–60 ms floor from `IWindowManager.captureDisplay` GPU readback (~20 ms per sample + compositing).

## Testing hooks

`TestReceiver` is guarded by `android.permission.DUMP` (adb shell only):

```
am broadcast -a app.pixelnav.SET_ENABLED -n app.pixelnav/.TestReceiver --ez on true|false
am broadcast -a app.pixelnav.STATUS      -n app.pixelnav/.TestReceiver
am broadcast -a app.pixelnav.PRESS       -n app.pixelnav/.TestReceiver --es button back|home|home_long|recents
```

## Building

Use JDK 17 or newer and Android SDK (`compileSdk 36`), point `sdk.dir` in `local.properties`, and run `./gradlew assembleDebug`.

## License

MIT, see [LICENSE](LICENSE).
