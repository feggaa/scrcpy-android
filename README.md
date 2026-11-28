# Scrcpy Android

An Android-to-Android scrcpy client. Control and mirror any Android device from another Android device via ADB over WiFi or USB OTG — no PC required.

> **Based on the original [scrcpy](https://github.com/Genymobile/scrcpy) by [Genymobile](https://github.com/Genymobile).**  
> This project reimplements the client side natively for Android using a built-in ADB implementation.

---

## Demo

[![Watch on YouTube](https://img.youtube.com/vi/UrtwvAFH8G4/maxresdefault.jpg)](https://www.youtube.com/watch?v=UrtwvAFH8G4)

---

## Features

- **ADB over WiFi** — connect wirelessly using Android's Wireless Debugging (pairing code or direct IP)
- **ADB over USB** — connect via USB OTG cable (no PC needed)
- **Screen mirroring** — live stream the remote device's screen
- **Picture-in-picture** — press Home during a connected stream to keep video and audio playing in Android's floating window
- **Interactive terminal** — offline xterm.js emulator backed by a persistent ADB shell-v2 PTY, with ANSI colors, cursor control, scrollback, and interactive command input
- **File Manager** — browse remote files, upload and download files, and view transfer history
- **Device list** — save and manage multiple devices with screenshots and metadata
- **mDNS discovery** — auto-detect nearby devices advertising ADB over WiFi
- **Device info** — shows model name and Android version per saved device
- **Self-connection** — connect the device to itself (great for Samsung DeX and desktop mode use cases)
- **Adaptive developer console** — dark-only interface with teal accents, scalable SVG icons, and layouts that adapt to phones, tablets, landscape, split-screen, and Samsung DeX

---

## Upcoming Features

- **App Management** — browse, install, and uninstall apps on the connected device
- **Copy & Paste** — sync clipboard between devices

---

## Requirements

- Android 8.0 (API 26) or higher on both devices
- **Wireless Debugging** enabled on the target device (Settings → Developer Options → Wireless Debugging)  
  _or_ a USB OTG cable for USB mode
- Developer Options enabled on the target device

---

## Getting Started

### 1. Enable Wireless Debugging on target device

1. Go to **Settings → Developer Options → Wireless Debugging**
2. Enable it and note the IP address and port shown

### 2. Connect from Scrcpy

1. Open **Scrcpy** on your controller device
2. Tap **+ New** → **ADB over WiFi**
3. Enter the IP and port (or use the pairing code flow for first-time setup)
4. Tap **Connect** — the device is saved for future use

### 3. Stream or Shell

- Tap **Stream** to mirror the remote screen
- Tap **Shell** to open an interactive ADB terminal

---

## USB OTG Connection

1. Plug the target device into the controller device via USB OTG
2. Tap **+ New** → **ADB over USB**
3. Accept the USB debugging prompt on the target device
4. Tap **Connect**

---

## Self-Connection (Samsung DeX & Desktop Mode)

You can connect a device **to itself** — useful when running Scrcpy in Samsung DeX, desktop mode, or any large-screen / windowed Android environment.

1. Enable **Wireless Debugging** on the device (Settings → Developer Options → Wireless Debugging)
2. Note the IP and port shown (it will be `127.0.0.1` or the loopback address)
3. Open **Scrcpy** on the same device
4. Tap **+ New** → **ADB over WiFi** and enter `127.0.0.1` with the port shown
5. Tap **Connect** — you can now mirror and control your own screen in a window

> **Tip for Samsung DeX users:** Launch Scrcpy from the DeX desktop, connect to `127.0.0.1`, then stream your phone screen into a resizable DeX window — no second device needed.

---

## File Transfers

Use the **Files** tab to upload a selected local file or download a remote file. Starting a transfer opens **Transfers** automatically; uploads and downloads belong to the connected workspace and continue when switching between Shell, Files, and Transfers. Keep the workspace open and connected until they finish; transfers are not resumable background jobs after leaving the workspace or restarting the app.

Uploads use the file provider's display name, including its extension, rather than its document ID. If no usable name is supplied, Scrcpy generates a name and adds an extension from the reported MIME type when available. Transfers and directory listing encode remote paths as UTF-8 with byte-based protocol lengths, including Arabic and other non-ASCII filenames.

Transfer progress is based on payload bytes written, with UI updates sampled about every 100 ms. Known-size transfers show bytes transferred, total size, and percentage; unknown-size transfers show the byte count with an indeterminate bar. Reaching 100% does not itself mean success: **Finishing…** remains visible while the transfer completes its final I/O and protocol response. Completed transfers display the actual byte count, and failures retain the last reported count.

For each download, Android's **Save as** picker lets you choose a destination and edit the suggested filename. Available locations depend on your installed document providers and Android's storage restrictions; Downloads, other writable folders, and supported external or cloud storage can be offered. The transfer starts only after you confirm the destination; cancelling the picker does not create a transfer. Existing downloads in Scrcpy's app-specific folder are not moved.

## Interactive Terminal

The **Shell** tab opens one persistent remote shell rather than launching a new command for every submission. Its working directory, environment variables, and shell history remain available while the workspace stays open, including when switching to **Files** or **Transfers**. The terminal uses a real PTY with ANSI rendering and reports window-size changes to the remote shell when the keyboard, orientation, or window size changes.

- Type directly into the terminal using the on-screen or hardware keyboard. The scrollable extra-key row includes Esc, Tab, Enter, arrow keys, Ctrl+C/D/Z/L/R, Home/End, and Page Up/Down.
- Use the **Terminal tools** menu to copy selected text, select all output, paste with a confirmation preview, adjust text size, or clear scrollback. Up to 5,000 lines of scrollback are retained; clearing scrollback does not restart the shell.
- Interactive programs can use cursor movement and alternate-screen mode, but must already be installed on the **target device**. Scrcpy does not install Linux tools or change the permissions granted to the ADB shell.
- The shell closes on disconnect or when leaving the workspace. After `exit`, reconnect the workspace to open another shell. Sessions are not restored after process termination or device disconnection.
- Keyboard controls become available once the remote PTY is ready. If startup takes longer than 30 seconds, the workspace reports whether the terminal page or remote shell failed to become ready; reconnect to retry.

An enabled, up-to-date **Android System WebView** with AndroidX WebKit web-message-listener support is required. The xterm.js scripts and styles are bundled inside the APK: no CDN or internet access is needed for rendering. The page cannot navigate to external sites, and remote escape sequences cannot access the Android clipboard. Pasting requires a user action and confirmation, with a limit of 16,384 characters per paste.

## Interface and Window Sizes

The app uses a consistent dark developer-console theme, independent of the device's light/dark setting. Device cards form a responsive grid on wider windows; connection forms stay width-constrained and scroll when space is limited. File rows expose additional metadata on wide screens, and file dialogs remain scrollable with the keyboard open. The terminal viewport accounts for keyboard insets and adjusts its remote PTY dimensions to the available space.

Both activities support resizing and rotation without recreating active sessions for these configuration changes. The stream viewport preserves the remote device's reported aspect ratio. Its control bar starts hidden; tap the floating controls button to reveal it and the close button to hide it again. The button starts at the top-right and can be dragged within the screen's safe area. Its position is retained while opening and hiding the bar during the session and adapts to rotation or window resizing; the expanded bar remains fixed at the top.

### Picture-in-picture and background playback

During a connected **Stream**, press Home or use the Home gesture to enter Android's picture-in-picture (PiP) window. Video and audio continue while the small window is visible. Drag the window using Android's controls; tap it to reveal the system controls and expand back to the full stream, or close it to end the stream. Scrcpy's control bar and floating button are hidden in PiP, and touches are not forwarded to the remote device until you return to the full stream.

PiP requires device support and permission in Android's **Settings → Apps → Special app access → Picture-in-picture → Scrcpy** (the path varies by device). Android 12 and newer use automatic Home-to-PiP transitions; Android 8–11 enter PiP when the user leaves the stream. Connecting and failed sessions do not enter PiP.

When the stream is no longer visible, such as when PiP is unavailable or the screen is locked, video rendering and audio playback pause while the connection stays open. Returning restores the decoder on the retained or recreated surface and requests fresh video; it does not depend solely on Android recreating the surface. A lost connection or an app process terminated by Android still requires a new session.

Interface icons are original SVG assets in `app/src/main/assets/icons`, rendered locally with AndroidSVG through the shared `SvgIcon` Compose component. They remain vector-based at different display densities and do not require a network connection. Shared colors, typography, and components live under `app/src/main/java/tech/devline/scropy_ui/ui`.

## Building from Source

```bash
git clone https://github.com/feggaa/scrcpy-android
cd scrcpy-android
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

Requires an Android Studio version compatible with Android Gradle Plugin 8.9.1, or JDK 17 and the Android SDK (API 36), plus CMake and Android NDK 28.2.13676358.

The NDK version is pinned so native ADB pairing libraries are built with 16 KB page-size support. A dependency constraint selects AndroidX Graphics Path 1.1.0 or newer instead of Compose's older transitive native library. Keep both requirements when updating dependencies; suppressing Android's compatibility warning does not fix native library alignment.

### Refreshing bundled terminal assets

Normal Gradle builds use the vendored assets and do **not** require Node.js or npm. When updating the terminal dependencies, use the pinned manifest and lockfile in `terminal/`:

```bash
npm --prefix terminal ci --ignore-scripts --no-audit --no-fund
npm --prefix terminal run sync-assets
```

The sync script copies xterm.js **6.0.0**, the fit addon **0.11.0**, their distribution styles/scripts, and their MIT licenses into `app/src/main/assets/terminal/vendor/`. Include the updated lockfile and vendored files when changing versions; retain both license files.

---

## Privacy Policy

The [privacy policy HTML](docs/privacy-policy.html) describes the app's data handling. Privacy contact: [laid.feggaa@gmail.com](mailto:laid.feggaa@gmail.com). After a successful deployment, the policy is available at [https://feggaa.github.io/scrcpy-android/privacy-policy.html](https://feggaa.github.io/scrcpy-android/privacy-policy.html).

### Publishing with GitHub Pages

The [Pages workflow](.github/workflows/pages.yml) publishes only `docs/` from the `v2` branch. It explicitly disables submodule checkout, so the unrelated BoringSSL submodule cannot block this static-site deployment. It does not build the Android app or run Jekyll, and no `gh-pages` branch is needed.

1. In **Repository Settings → Pages → Build and deployment → Source**, select **GitHub Actions**, not **Deploy from a branch**.
2. Commit and push the workflow and policy files to `v2`.
3. In **Actions → Deploy privacy policy to GitHub Pages**, wait for deployment to succeed. If the files were already pushed before switching the Pages source, select **Run workflow** and choose `v2`.
4. Open the policy URL above. The site root may return 404 because the published folder contains the policy page rather than an `index.html` homepage.

Later pushes to `v2` that change `docs/` or the Pages workflow redeploy automatically. Local edits alone do not update the hosted policy. If environment protection blocks deployment, ensure the `github-pages` environment permits deployments from `v2`.

## Legal & Disclaimer

This app is intended for **development and testing purposes only**.

- You must own or have **explicit authorization** to connect to any target device.
- Unauthorized access to devices may violate local laws and regulations.
- This project is not affiliated with or endorsed by Genymobile.
- The developer assumes no liability for misuse.

---

## Credits

- Original **scrcpy** desktop tool: [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy)
- Terminal emulator: **[xterm.js](https://github.com/xtermjs/xterm.js)** and its fit addon (MIT licensed; licenses bundled with the assets)
- Android client developed by **[Rabi3](https://github.com/feggaa)**
