# WiFi Audio Streamer 2.2 preview

## Build on Windows

Open the extracted project root in Android Studio. Use JDK 17 and Android SDK 34. From Command Prompt, run the following in the directory containing gradlew.bat.

```bat
gradlew.bat assembleDebug
```

The APK is in app\build\outputs\apk\debug. A debug build with a different signing key cannot update the original app. For side-by-side testing, add an applicationIdSuffix to your local debug build or use the separate preview APK. Keep keystores out of Git.

## Connect Android and a browser

Serve docs/ on an HTTPS site, or on localhost for laptop development. GitHub Pages can publish this folder. Opening index.html from disk is insufficient. The Android build bundles these same files, so rebuild after edits. Use a current Android System WebView and connect both devices to the same non-isolated Wi-Fi.

- **Android sends** — In Host, set Internal Audio on for supported app audio, or off for microphone. Tap **Send audio to PWA**. Grant the required permissions and tap again if necessary. Choose **Create invitation** in the pairing screen. Open **Listen** on the laptop.
- **Laptop sends** — In the browser use **Host**, select microphone or a supported tab with audio sharing enabled, then **Create invitation**. On Android choose **Listener → Listen to a PWA host**.
- **Both directions** — On the listener scan the invitation QR or paste the host's WA1 code and tap Continue. On the host scan the reply QR or paste the listener's WA2 code and tap Continue. Copy codes privately. The large IP QR on the regular Android host screen belongs to the older LAN player. Use the QR inside the pairing screen for WebRTC.
- Keep both pairing screens open. End session or press Android Back to stop capture. If the device rejects pairing, check local network access, browser WebRTC permissions and Wi-Fi client isolation, then start a fresh session.

The new WebRTC mode carries one-way audio to one listener. It uses its own pairing exchange and opens no legacy HTTP, discovery or raw TCP servers on Android. PINs, screen sharing, intercom, Nearby Scan and speaker sync remain separate LAN features. Android system audio depends on the source app permitting capture. The desktop Python tool is optional and separate.

## Verification

Run the existing Node tests with Node 20+. For tests/pairing.cjs install Playwright and point CHROMIUM at a local Chromium executable. The pairing test substitutes an Android bridge and simulated ICE addresses. It checks both directions of SDP and QR exchange and the stereo PCM conversion. It does not verify real Android hardware, live media delivery or discovery over a physical LAN.

Before release try a phone and laptop in both directions, verify sound and mute, decline capture permission, end sessions from each side, and confirm the Android recording notification disappears. Recheck ordinary Nearby Scan with two Android phones.
