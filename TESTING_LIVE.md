# Testing phone-only live video

No internet, router or server: the broadcaster's phone opens a hotspot and sends video to the
phones on it. Viewers can open their own hotspot and pass it on.

Install **wichat-live-test-apk** from the latest GitHub Actions run on every phone. It appears as
"WiChat Test" next to the normal app and doesn't touch it. Create an account in it (any username,
"No internet? Create it on this phone only").

## 1. Two phones
1. Turn off mobile data on both. Leave Wi-Fi, Bluetooth and Location on. Turn off any hotspot.
2. Phone A: camera icon at the top → **Go live**. Allow what it asks, including *precise* location.
3. Phone B: camera icon → **Scan a live code** → tap **Connect** when Android asks.
4. Check picture upright, sound in step, delay (expect roughly half a second to a second).
5. On A try flip camera, mute, and pressing Home for a while (the picture should carry on).
6. On B walk away until it says "Reconnecting", then come back.

## 2. Passing it on (three phones or more)
1. Phone B: **Help more people watch**. The button only shows on phones that can be on one hotspot
   and run another at the same time.
2. Phone C, out of A's range but near B: scan **B's** code.
3. A should show both people. End on A: all phones should say it has ended.

## 3. How many?
Add phones to one hotspot until one is refused, and note the number and phone model. Repeat with
360p and 720p. Note how hot the phone gets and the battery used in 15 minutes.

Please write down phone model, Android version, and any message on screen for whatever fails.
