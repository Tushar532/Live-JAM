# LiveJam Capture (Android)

Streams the sound that other apps on your phone play into a LiveJam session.

- Works with apps that allow their sound to be captured (YouTube Music and similar).
- Spotify blocks capture, so it will stay silent.
- "Play on this phone too, in sync": silences the original music (volume 0) and plays a delayed copy
  on the alarm volume, so this phone lines up with the listeners. Turn it off for earphones or Bluetooth.
- Build: push this folder to GitHub. The workflow in `.github/workflows/android.yml` builds the APK.
  Open the repository on GitHub, then Actions, the latest run, and download `LiveJam-Capture-apk`.
- Uninstall the previous version before installing a new build (each build is signed with a new debug key).
