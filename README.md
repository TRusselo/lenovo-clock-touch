# Lenovo Clock Touch

A [Kiosk Satellite](https://kiosksatellite.com) plugin for the **Lenovo Smart Clock Gen 1** (`sparrow`, MT8167S) that exposes accelerometer-detected taps on the device as Kiosk Satellite **Gesture triggers**, with configurable sensitivity, multi-tap timing, a screen-touch filter, and a live tap tester.

[![Install in Kiosk Satellite](https://kiosksatellite.com/img/badges/plugin-add.svg)](https://kiosksatellite.com/redirect/plugin/?repository=TRusselo/lenovo-clock-touch)

Install link: <https://kiosksatellite.com/redirect/plugin/?repository=TRusselo/lenovo-clock-touch>

[<img src="https://github.com/user-attachments/assets/2d889b1b-d810-42e5-834c-73a92b9e0966" width="25%">](https://buymeacoffee.com/hfaumogyb)   

## Works on both of the clock's systems

One plugin, the same triggers and settings. It finds out by itself which system the clock runs.

| | Lenovo's system (stock, or with the root/KS installer) | LineageOS for the clock |
|---|---|---|
| Taps | Lenovo's own app, no root | The system's touch service, no root |
| Sensitivity, screen-touch filter, CPU temperature | Root helper | The system's touch service, no root |
| Slam, shake, positions | Root helper | Android's motion sensor, no root |
| Cover top | Proximity sensor, no root | Proximity sensor, no root |
| Screen rotation | Root helper | Android's own **Auto-rotate screen** |

Wherever this page says something needs root, that is about Lenovo's system. LineageOS support is new in 0.6.0. Use 0.6.2 or newer: it follows how that system turns the motion sensor with the screen. 0.6.0 also often took firm double and triple taps for the clock being moved.

## Features

- **Single, Double, and Triple tap gesture triggers** (`Single tap`, `Double tap`, `Triple tap`)
- **Zero-root tap detection** via the clock's pre-installed Android Things OEM service (`com.google.android.things.sparrow.oem/.SparrowService`)
- **Configurable hardware tap sensitivity (1–10)** tuning the Bosch BMA253 accelerometer over `/dev/i2c-0` (`0x18`), restored automatically if Lenovo's Things app resets the chip
- **Screen-touch filter**: ignores taps caused by pressing the screen (on by default, needs root)
- **Motion gesture triggers** (`Slam`, `Shake`, `Face down`, `Left side`, `Right side`), with taps caused by a slam or shake ignored (on by default, needs root)
- **Cover top trigger**: hold a hand on or just over the top edge for about a second (proximity sensor, no root needed)
- **CPU temperature** as a Home Assistant sensor and an Overview tile (on by default, needs root)
- **Screen rotation**: stand the clock on a chosen side and the screen turns to portrait; back on its base it returns to landscape (off by default, needs root)
- **Configurable tap timing window** (`150–1000 ms`, default `450 ms`) for detecting 2nd and 3rd taps
- **Live Tap Tester** on the plugin settings page showing `Tap Detected: Single`, `Double`, or `Triple` with inter-tap timing

## Installation

### Install button (Recommended)

Use the button below to open Lenovo Clock Touch in your Kiosk Satellite, review it and choose **Trust and install**.

[![Install in Kiosk Satellite](https://kiosksatellite.com/img/badges/plugin-add.svg)](https://kiosksatellite.com/redirect/plugin/?repository=TRusselo/lenovo-clock-touch)

Link: <https://kiosksatellite.com/redirect/plugin/?repository=TRusselo/lenovo-clock-touch>

### Manual

1. Open **Settings > Plugin Manager** in Kiosk Satellite and turn on **Enable Plugins**.
2. Choose **Add plugin**, paste `https://github.com/TRusselo/lenovo-clock-touch` and choose **Preview**.
3. Review the plugin and choose **Trust and install**.
4. New plugins start disabled: turn **Lenovo Clock Touch** on from its row.

### Updates

Kiosk Satellite checks this repository's latest release a minute after it starts and every 12 hours. When there is a newer version the plugin's row shows **New version**; tap **check for updates**, review it and choose **Trust and update**. Your settings are kept. Updates never install on their own.

Only repository installs get updates. If you installed a ZIP from **Developer Tools > Install from ZIP**, uninstall it (this deletes its settings) and install from the repository once.

## Assigning Tap Actions

> [!WARNING]
> **Use Single tap with caution: it can fire by accident.** Bumping the clock, putting something down on the table, a door slamming or pressing the screen hard can register as one tap. Map Single tap only to something harmless, and use Double or Triple tap for anything that matters.

This plugin uses Kiosk Satellite's native Gesture triggers:

1. Enable **Lenovo Clock Touch** in **Settings > Plugin Manager**.
2. Open **Settings > Gestures > Add Gesture > Plugin Trigger**.
3. Pick **Single tap**, **Double tap**, or **Triple tap** and assign any Kiosk Satellite or Home Assistant action.

## Testing Sensitivity & Timing

Open the **Lenovo Clock Touch** settings page:

- Adjust **Tap sensitivity** (`1` = firmest, `7` = stock `375 mg`, `10` = lightest `125 mg`) and **Tap timing window**.
- Tap the top of the clock 1, 2, or 3 times — **Tap Tester** displays `Tap Detected: Single`, `Double`, or `Triple` along with the tap gap timing.
- By default, **Pause gestures while testing on this page** keeps your mapped gestures from firing while the settings page is open.

## Screen-Touch Filter

A firm press on the screen can shake the clock enough to register as a tap. With **Ignore taps from touching the screen** on (the default), taps that happen while the screen is touched, or within 300 ms of a touch, are ignored. The Tap Tester shows `Ignored: screen was being touched` when this happens.

The filter reads the touchscreen (`/dev/input/event1`), which only root can open, so it needs root (below). Without root, taps still work, just without the filter: the status reads `Screen-touch filter needs root` and no root setup card is shown unless you also changed the sensitivity. If root is refused, the plugin doesn't ask again until you change the sensitivity or the filter setting, or restart the plugin.

While the filter is on, a triple tap fires 150 ms after the third tap instead of at once, so a touch report that arrives late can still cancel it. Single and double taps are not delayed.

## Motion Gestures

With **Motion gestures** on (the default), the root helper reads the accelerometer 50 times a second and adds five triggers:

| Trigger | When it fires |
|---|---|
| `Slam` | Picking the clock up and bringing it down hard (at least **Slam strength**, default 1.9 g) in the same position. A hit on a clock that wasn't picked up first is never a slam, however hard |
| `Shake` | Shaking back and forth: at least 4 strong swings within 1.5 s |
| `Face down`, `Left side`, `Right side` | The clock comes to rest in that position for about a second |

- Upright, standing on its base, is the clock's resting position, not a gesture. Going back to it re-arms the other positions.
- Position triggers fire only when the position changes, never for the position the clock is in when the plugin starts. Setting the clock down hard in a new position counts as the new position, not as a slam.
- Taps the chip reports during a slam or shake, or while the clock is being turned or set down in a position (including back on its base), are ignored, so these don't also fire `Single tap`. For about a second after it settles in a new position, taps are still ignored; a clock resting in any position takes taps normally.
- If the clock doesn't stand on its own base, stand it the way it normally sits and press **Set current position as upright**.
- The settings page shows the live accelerometer reading and the current position, and the tester shows `Gesture Detected: Slam` and so on. **Pause gestures while testing on this page** applies to these too.
- The helper only reads the chip for motion, and uses about 1–2 % of one CPU core.
- Without root, motion gestures are off and the status says `Motion gestures need root`.

## Cover Top

The clock's light/proximity sensor (Lite-On LTR-578) sits in the **top edge**. With **Cover top gesture** on (the default), holding a hand on or just over the top edge for about a second fires the `Cover top` trigger: for example, map it to snoozing an alarm and keep a tap for stopping it (the idea from [lenovo-clock-ha-kiosk#13](https://github.com/TRusselo/lenovo-clock-ha-kiosk/issues/13)).

- It works within about **2 cm** of the top edge, or touching it. At 3 cm or more the sensor barely notices a hand.
- **Waving doesn't work**: Lenovo's driver reports the sensor at most every 0.6 s, so a wave is over between readings. Hold the hand there.
- A quick tap on the top edge doesn't count as a cover (it needs two readings in a row), and taps made while a hand covers the top are ignored.
- It fires once per cover; take the hand away to use it again.
- No root needed: the plugin reads the sensor through Android. The settings page shows the live reading while it is open.

## Screen Rotation

Turn on **Rotate screen when stood on its side** and pick **Left side down** or **Right side down**. Standing the clock on that side for about a second turns the screen to portrait, the right way up; standing it back on its base returns it to landscape. Face down and the other side never rotate it.

- **Set Kiosk Satellite's Screen orientation to Automatic** (Settings > Screen). A forced orientation there overrides the plugin; the status then says `Screen rotation blocked`.
- The chosen side's gesture trigger stays in the Gestures list (plugin triggers are fixed in the manifest) but doesn't fire while rotation is on.
- The clock installer (`lck`) locks landscape the same way (`accelerometer_rotation 0`, `user_rotation 1`), so Kiosk Satellite on Automatic plus this plugin stays in landscape when the clock is upright.
- The plugin sets Android's rotation through root (`accelerometer_rotation 0`, `user_rotation 1` for landscape, `2` for left side down, `0` for right side down) and puts back the values it found when rotation is turned off or the plugin stops.
- **On LineageOS** this setting does nothing: turn on **Settings > Display > Auto-rotate screen** in Android instead. It follows either side, and both sides' triggers keep firing.
- With Kiosk Satellite on Automatic and rotation off, Android decides the orientation itself. Clocks set up with the root/KS installer stay in landscape; if yours comes up in portrait, set Kiosk Satellite back to Landscape when you don't use rotation.

## CPU Temperature

Kiosk Satellite normally shows a Temp tile on its Overview, but on this clock it can't read the temperature: the kernel exposes it, but SELinux lets only root read it. With **Publish CPU temperature** on (the default), the root helper reads it every 30 seconds and the plugin publishes:

- a **CPU temperature** sensor (°C, device class `temperature`, state class `measurement`) for Home Assistant, for example to alert on overheating, and
- a **Temp** tile on the Kiosk Satellite Overview, which turns to a warning at 80 °C.

Notes:
- It is the processor's temperature (`mtktscpu` thermal zone), not the room's. The clock has no room temperature sensor. A busy clock runs at 60–70 °C, an idle one around 40 °C.
- The other zones are left out: `mtktspmic` (the power chip) just follows the CPU, and `mtktswmt` (the Wi-Fi/Bluetooth chip) always reads 0.
- Without root the sensor shows no data and there is no tile.
- Requested in [lenovo-clock-ha-kiosk#15](https://github.com/TRusselo/lenovo-clock-ha-kiosk/issues/15).

## Enabling Root (SU)

Only for Lenovo's system. LineageOS for the clock needs no root.

Tap detection works out of the box at stock Lenovo sensitivity (`375 mg`, level `7`) without root. Root (SU) is needed to change the sensitivity, for the screen-touch filter, motion gestures, screen rotation and the CPU temperature. Shizuku is not used.

The plugin runs one small root helper while it is enabled (one Magisk "granted" toast per start). It keeps your sensitivity applied, restores it if Lenovo's Things app resets the chip, reports screen touches and detects motion gestures. It exits when the plugin stops.

Clocks set up with the installer are already rooted, but Kiosk Satellite still has to be allowed in Magisk. To allow it by hand:

1. **KS Settings > App Launcher > Enable App Launcher**
2. **Edit Apps > enable Magisk**
3. Enable **Return Automatically when untouched** and set time to **30 seconds**
4. Open **KS slideout menu > Apps > Magisk > SU > + (add) > Kiosk Satellite > BACK** (top right)
5. Wait **30 seconds** to return to KS
   - If the timeout doesn't work or you get stuck, pull the power to reboot.
6. Return **Return Automatically** and **time** settings to how you choose.

Levels 1–8 and 10 keep Lenovo's ±4g accelerometer range. Level 9 (`188 mg`) needs ±2g, which is the only way the chip can do that threshold.

## Building

Requires Python 3, JDK 17+, an Android SDK with `build-tools` (`d8`) and a platform jar, and the Android NDK (`$ANDROID_HOME/ndk` or `$ANDROID_NDK_HOME`).

```sh
python3 tools/test.py
python3 tools/build.py
```

The built package is written to `dist/lenovo-clock-touch-<version>.zip` and can be installed locally via **Settings > Plugin Manager > Developer Tools > Install from ZIP** (for testing; ZIP installs don't get updates).

## Releasing

Publish a GitHub release tagged `v<version>` (for example `v0.2.0`), not a draft or prerelease. The **Build release plugin** workflow tests and builds the tagged source with the Android SDK and NDK and attaches `kiosk-satellite-plugin.json`, the ZIP and its `.sha256`. Kiosk Satellite only accepts those files when the workflow uploaded them, so don't attach them by hand. To rebuild an existing release, run the workflow manually with its tag.

## License

MIT (see `LICENSE`). The compile-only Kiosk Satellite SDK in `sdk/` is Apache-2.0.
