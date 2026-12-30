# Installable WiFi Audio

The standalone app in `docs/` pairs two browsers on the same local network. Serve this directory over HTTPS or localhost. On GitHub Pages the publishing source can be a branch's `/docs` folder. All paths are relative. There is no server-side code, account, remote signaling service or audio relay.

1. Open the same app on both devices. Install via the browser menu if available, or keep using the tab.
2. Select Host and choose a microphone or share a tab with audio enabled. Screen sharing may show a capture indicator, but only the audio track is added to WebRTC. Browser and OS support for tab and whole-system sound varies.
3. On the second device choose Listen. Scan the invitation or paste its code and select Continue.
4. Return the listener's QR or reply code to the host and select Continue. Keep codes private. They contain local network connection information. Use a private message if the second device has no camera.
5. End session to release capture. Closing the tab also releases capture. Re-pair after changing networks.

This version supports one listener per session. Use the browser on both ends or [connect the Android 2.2 app](COMPATIBILITY.md) in PWA mode. TCP discovery is separate. Networks with client isolation or managed browsers that block direct WebRTC can prevent connections. The service worker stores the static interface only. Increment its cache version when changing assets.

## Bundled dependencies

The QR and compression helpers in `vendor.js` were bundled using esbuild 0.25.0, qrcode 1.5.4, jsqr 1.4.0 and fflate 0.8.2. See `docs/LICENSES.txt`. To rebuild, install these versions in a temporary directory and create an entry module with the following exports.

```js
export {toCanvas} from "qrcode";
export {default as decode} from "jsqr";
export {zlibSync,unzlibSync,strToU8,strFromU8} from "fflate";
```

Run `npx esbuild entry.js --bundle --minify --format=esm --outfile=vendor.js` there and copy the result to docs.
