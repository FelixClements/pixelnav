# Pixel Nav

Experimental Android 16 app that gives the 3-button navigation bar on ColorOS 16 (tested on Realme 14 5G / RMX5070) the look and behaviour of a Pixel.

## How it works
- **Hides ColorOS buttons safely:** calls `IStatusBarService.disable(DISABLE_HOME | DISABLE_BACK | DISABLE_RECENT, token, "com.android.shell")` through Shizuku using its own binder token. It combines cleanly with Pixel Shade's `DISABLE_EXPAND` flag (`0x00010000` + `0x01600000` = `0x01610000`) and auto-clears immediately if Pixel Nav stops or crashes.
- **Pixel Android 16 icons & feedback:** draws solid geometric `◀ ● ■` buttons in a `TYPE_ACCESSIBILITY_OVERLAY` window with wide-oval `KeyButtonRipple`, subtle press scale, and haptics.
- **Adaptive light/dark tinting:** runs a Shizuku `UserService` (`SamplingService`) using SurfaceFlinger's `CompositionSamplingListener` for live 60Hz median-luma sampling behind the nav bar (with automatic `AccessibilityService.takeScreenshot` fallback).
- **Actions:**
  - **Back (`◀` / `▼`):** `GLOBAL_ACTION_BACK`. Rotates smoothly to `▼` when the keyboard is open; seamlessly covers ColorOS's forced-visible `▽` with the keyboard's sampled bar colour and shows the Pixel keyboard switcher button (`IInputMethodManager.onImeSwitchButtonClickFromSystem`).
  - **Home (`●`):** `GLOBAL_ACTION_HOME` (+ `ACTION_CLOSE_SYSTEM_DIALOGS`). Long-press launches Google Assistant / Gemini (`IInputManager.injectInputEvent(KEYCODE_ASSIST)`).
  - **Recents (`■`):** opens Pixel Recents (`app.pixelrecents/.RecentsActivity`) via Shizuku with a custom task animation (`makeCustomTaskAnimation`), and double-pressing performs Pixel quick-switch (`IActivityTaskManager.startActivityFromRecents`).
- **Auto-hide & rotation:** automatically hides in immersive/fullscreen apps and on the lock screen (restoring native disable flags while locked), and moves to the side edge in landscape (`ROTATION_90` / `ROTATION_270`).

## Turning it off
Toggle **Use Pixel navigation bar** off in the Pixel Nav app, disable **Pixel Nav** in Accessibility settings, or force-stop the app. The ColorOS navigation buttons return immediately.
