# Taalhulp for Android (Pixel 9)

The Android version of the Taalhulp keyboard, in Kotlin. It uses the same servers as the iPhone
version (LanguageTool, Ollama on the PC with the Pi as backup, the translation server) and the same
prompts.

## What it does

- **Typing:** EN / DE / NL QWERTY with the same long-press accents and web endings, shift (tap
  twice for caps lock), delete that repeats and speeds up while held, auto-capitals, double space
  for a full stop, number and symbol pages. Hold the language key to switch to another keyboard.
- **Grammar chips:** LanguageTool checks the text before the cursor after a short pause. 🔴 error,
  🔵 optional tip. Tap a chip: **→ fix** to accept, **Explain** (AI), **Ignore**.
- **✦ tools:** *Is this correct?*, *Improve* and *Translate* work on the selected text, or the
  whole text field when nothing is selected. Android hands a keyboard the whole text directly, so
  this works in WhatsApp and mail apps without the iPhone's workarounds. **Select all** selects the
  whole text field; **Paste** puts the copied text in the text field.
- **Translator:** type in the box above the keys, tap **Paste** for copied text, or tap **Use my
  text**; **Replace** / **Insert**
  puts the translation in. Dutch ↔ English goes to your translation server (PC, then Pi); German,
  or both servers off, goes to the AI helper.
- **AI helper:** local (Ollama: PC first, Pi as backup, model dropdown, "Let the model think" off
  by default) or Claude.
- **Trackpad:** hold the space bar and slide; rest your finger at the left or right edge to keep
  the cursor moving.

Not yet (iPhone only for now): autocorrect and the suggestion bar, the offline de/het checker, the
trained touch map, text expansions and the Learn tab.

## One-time setup

1. **Signing key → GitHub** (so every build can update the previous one). The key was made on the
   PC in `%USERPROFILE%\.taalhulp-android\` (never commit it). Open
   `%USERPROFILE%\.taalhulp-android\github-secrets.txt` and add its two values on GitHub:
   repository → **Settings** → **Secrets and variables** → **Actions** → **New repository
   secret**: `TAALHULP_KEYSTORE_BASE64` and `TAALHULP_KEYSTORE_PASSWORD`. Keep a backup of that
   folder: with a different key, Android only installs a new build after uninstalling the old one
   (which also removes its settings).
2. **Push.** The *Android* workflow runs the tests, builds a signed APK and puts it in the
   `latest` release as **Taalhulp.apk**.
3. **On the Pixel:** open `https://github.com/BiggusVickus/Keyboard/releases/latest` in Chrome,
   tap **Taalhulp.apk**, and allow Chrome to install apps when asked (once).
4. Open the **Taalhulp** app: **Open keyboard settings** → turn on Taalhulp (Android warns that a
   keyboard can read what you type; that is how keyboards work: Taalhulp only sends text to
   LanguageTool and the AI you choose) → back in the app, **Choose keyboard**.
5. Fill in your servers, like on the iPhone (Tailscale addresses work everywhere).

**Updates:** download and open the new Taalhulp.apk the same way; settings stay. Android backup
(Settings → System → Backup) also restores them after a reinstall.

## Building and testing on the PC

No Android Studio needed; Docker is enough:

```sh
cd android
docker run --rm -v "$PWD:/project" -v taalhulp-gradle:/root/.gradle -w /project \
    ghcr.io/cirruslabs/android-sdk:35 ./gradlew :app:testDebugUnitTest :app:assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

(In Git Bash on Windows, put `MSYS_NO_PATHCONV=1` in front and use `$(pwd -W)` for `$PWD`.)
A debug APK is signed with a different key than GitHub's builds, so install one or the other.

## Layout

```
app/src/main/java/com/victorpiaskowski/taalhulp/
  core/   No Android code, unit tested (app/src/test): layouts, settings, LanguageTool,
          AI clients (Claude, Ollama + PC → Pi fallback), prompts, translation servers
  ime/    The keyboard: TaalhulpInputMethodService (typing, chips, panels), KeyboardView
          (drawing and touches), FieldText (reading and replacing the whole text), Ui
  app/    The Taalhulp app (Jetpack Compose): setup and settings
```
