# SpatialLinux

Debian 13 running on Android with PRoot (no root required). Each app gets its own window. Designed with spatial computing headsets in mind.

## Setup

1. Enable developer mode and USB debugging on the device; accept the debugging prompt.
2. Build/install: `./gradlew installDebug` (needs JDK 17+ and the Android SDK), or open the folder in Android Studio and press Run.
3. (Optional) Turn off Android's 32-process limit:
   `adb shell settings put global settings_enable_monitor_phantom_procs false`. This turns off the 32-process limit on Android. Otherwise the system will kill the windows if you have more than two open.

## How it works

- **Debian via proot.** On first launch we download a Debian image and unpack it into the app's storage. It's about 30 MB. This sets up a fully working Debian system. Then we use Termux's [PRoot](https://wiki.termux.com/wiki/PRoot) to execute binaries from there.
- **Windows.** To run an app we start it normally under Linux on a separate virtual Xvnc display. Then we start an Android activity to display it in a separate window. The `RfbClient` (a small VNC client) receives the X screen as RGBA frames, and pointer/keyboard input goes back as VNC events.
- **Dock.** The Dock window shows every app found in Debian's `.desktop` files (`DesktopApps`,
  rescanned every 3 s). You can modify files in `/usr/share/applications/` to add whatever you want to the dock.
- **Linux Service.** There's a service responsible for integrating Linux with the outer Android system: 1) opening links in the browser 2) audio output and microphone input.

## Moving files to/from linux

In the linux system, `/root/shared` is mapped to `<headset>\Internal shared storage\Android\data\com.vladimir.spatiallinux\files\shared`. To copy files in/out you can just place them in that folder in android. You can also copy files from your computer to that folder.

Note that folder has some special properties, like you can't execute programs from it or have symlinks, so if you want to run programs copy them from that folder to another place within linux.

## Troubleshooting & FAQs

### Signing in (e.g. Google sign in to Claude Code)

TL;DR: If you're trying to sign into an app, 1) install Chromium 2) open settings in the dock and turn on "Use Linux browser for links".

The usual sign-in flow for apps is the app opens a link (with xdg-open) like `https://accounts.google.com/o/oauth2/v2/auth?...`. The OS has the browser open that link. The browser has cookies stored which let the user log in. Then the browser tells the OS to open a link like `claude://login/google-auth?code=…`. The OS opens it via the registered app, and this gives the sign-in token to the app.

The issue here is SpatialLinux can't register to be the opener for arbitrary links, so if you're using your default Android browser then the app within Linux won't be able to receive the link. The work-around is to open the first link with a browser that itself runs within Linux.

### Apps not working

If your app is an Electron app, it needs a `--no-sandbox` flag to run as the root user. Some apps also need `--password-store=basic` to work. These should be automatically added, but you can check the .desktop files for those apps to double check.

## License

[MIT No Attribution](LICENSE). Third-party components and their licenses:
[`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).
