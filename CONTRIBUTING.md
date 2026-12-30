# Contributing to WiFi Audio Streamer

Start with the [user manual](https://pkarthikmohan.github.io/wifi-audio-streamer/guide.html) and the [code of conduct](CODE_OF_CONDUCT.md). Documentation fixes, device compatibility reports and small, focused patches are welcome.

## Report a problem

Search [existing issues](https://github.com/pkarthikmohan/wifi-audio-streamer/issues) first. If you find a match, add any new reproduction details there. Otherwise [choose an issue form](https://github.com/pkarthikmohan/wifi-audio-streamer/issues/new/choose). Include both ends of the stream, for example Windows x64 host to Android 14 listener. Distinguish the GitHub release tag from each app’s build number.

Remove PINs, pairing codes, QR images, local addresses, usernames and private recordings. For a possible security problem, use [private reporting](SECURITY.md).

## Run the part you are changing

Fork the repository, clone your fork and create a topic branch from main. Run commands from the project root.

- **Android** — Open the project in Android Studio with JDK 17 and Android SDK 34. Run `gradlew.bat assembleDebug` on Windows or `sh gradlew assembleDebug` on Linux or macOS. The debug APK is under `app/build/outputs/apk/debug/`. Use a test device to avoid signing conflicts with a release installation.
- **Desktop** — Create a Python virtual environment, activate it and run `python -m pip install -r desktop/requirements.txt`, then `python desktop/app.py`. The command-line host in `desktop/host.py` also needs FFmpeg with libopus.
- **Website and player** — Run `python -m http.server 8000 --bind 127.0.0.1 --directory docs` and open http://127.0.0.1:8000/. For pairing on separate devices use HTTPS. The Android build also bundles this player. Check [browser notes](BROWSER.md) and update the cache version and build query in `docs/sw.js` when changing cached files.

## Test and submit

1. Run the checks relevant to your changes. For WAV playback use `node --test tests/player.test.js` with Node 20 or newer. For the desktop host run `python tests/desktop.py` with FFmpeg installed and local ports 50006, 50007 and 8080 free. For simulated browser pairing run `node tests/pairing.cjs` with Playwright and Chromium installed. Set `CHROMIUM` to the executable path if needed.
2. For streaming changes, try a short test tone on a trusted network. Check connect, playback, disconnect and reconnect. Include a wrong-PIN check if pairing changed. State which checks used real hardware.
3. Review your diff. Leave out signing keys, local settings, generated packages and build directories.
4. Push your branch and open a pull request against main. Describe the result, link the issue and list any checks you could not run.

Keep dependency notices intact, including [browser licenses](docs/LICENSES.txt). Only submit work you have permission to contribute under the [MIT License](LICENSE).
