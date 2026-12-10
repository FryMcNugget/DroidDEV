# DroidDEV

A coding agent on your Android phone, for building Android apps and changing phone features with the agent doing the work.
Claude Code, Codex or OpenCode run in Ubuntu 24.04 inside the app, with git, GitHub, JDK 17, the Android SDK and Gradle,
and the agent reaches the phone itself through wireless debugging: it installs what it builds, takes screenshots, reads
crash logs and changes settings.

## What it has

- **Chat**: a text box with voice dictation, attachments, tool approvals, chat history, model, effort and permission modes, plan limits and context usage.
- **Agents**: Claude Code, OpenAI Codex, or OpenCode with any provider's API key or your own OpenAI-compatible server.
- **Files**: browse and read the project folder, attach files to the chat, and a coloured `git diff` of what changed.
- **Terminal**: a login shell in Ubuntu, with Esc, Tab, Ctrl, Alt and arrow keys.
- **GitHub**: device sign-in for `gh` and git, commits as your account's no-reply address.
- **Android builds on the phone**: JDK 17, SDK platforms 34 and 35, and Google's aapt2 under qemu, set up for every project.
- **Phone control**: guided wireless-debugging pairing, which also turns off Android 12+'s child-process limit so long builds
  are not killed, and lets the app turn wireless debugging back on after a reboot. The `phone` helper gives the agent
  screenshots, UI dumps, taps, installs, crash logs and `adb shell`.
- **Background work**: a foreground notification while the agent works, with Stop; replies and approvals can be answered from the notification.
- **Voice**: dictation into the chat, and an option to read replies aloud.
- **Projects**: new-app templates (Compose, Quick Settings tile, accessibility service, widget) and release signing keys kept in `/root/keys`.
- **Sharing**: share text or files from any app into the chat. Ctrl+N, Esc and Ctrl+1–4 on a hardware keyboard.

## Limits

- arm64 phones on Android 13 or later. No NDK, CMake or native builds, and no emulator: apps are tested on the phone itself.
- Sideload only. The app downloads and runs Linux programs, which Google Play does not allow.
- The first setup downloads Ubuntu (about 30 MB) and then the agent and build tools; with everything installed it uses about 2 GB.

## Building

```sh
./gradlew assembleRelease
```

Release builds are signed with the key named in `~/.android/droiddev-release.properties` (or `$DROIDDEV_SIGNING`).

## Licence and sources

DroidDEV is GPL-3.0 (see `LICENSE`). Its agent, setup and pairing code comes from [DroidDeck](https://github.com/Droid-Deck/DroidDeck).
`app/src/main/jniLibs/arm64-v8a/libproot*.so` is Termux's proot (GPL-2.0) with DroidDeck's patches; `tools/proot` has the
source pin, the patches and the build script that make it.
