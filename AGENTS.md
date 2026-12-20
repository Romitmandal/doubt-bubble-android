# AGENTS.md — AI Coding Agent Handoff & Rules

Read this file **and** [`PROJECT_CONTEXT.md`](PROJECT_CONTEXT.md) before modifying any code in `Romitmandal/doubt-bubble-android`.

---

## 1. Hard Infrastructure & Workflow Rules

1. **ZERO Local Execution:**
   - **NEVER** run `./gradlew`, `gradle`, Android SDK tools, `adb`, or heavy builds locally on the user's phone (no PC/laptop is available).
   - All compilation, packaging, and APK generation happen **exclusively on GitHub Actions** via `.github/workflows/android-build.yml`.
2. **CI Workflow & Artifacts (`.github/workflows/android-build.yml`):**
   - Triggers on `push` to `main` and `workflow_dispatch`.
   - Builds `gradle assembleDebug --no-daemon --stacktrace` on `ubuntu-latest` (JDK 17 Temurin, Gradle 8.7).
   - Uploads `app/build/outputs/apk/debug/app-debug.apk` as artifact **`doubt-bubble-debug-apk`**.
   - Auto-creates/updates GitHub Release `v${versionName}` with asset **`DoubtBubble-debug.apk`**.
   - For **documentation-only commits** on `main`, include `[skip ci]` in the commit message so CI does not run unnecessarily or overwrite the active release asset.
3. **Permanent Signing (`app/fixed-debug.keystore`):**
   - `app/build.gradle.kts` configures `signingConfigs.getByName("debug")` to use `app/fixed-debug.keystore` (`storePassword = "android"`, `keyAlias = "androiddebugkey"`, `keyPassword = "android"`), shared by both `debug` and `release` build types.
   - **NEVER** delete `app/fixed-debug.keystore`, revert to ephemeral runner keystores, or add GitHub Secrets decode steps—doing so causes `"App not installed as package conflicts with an existing package"` errors and forces uninstalling (wiping local `doubts.json`).
4. **Versioning (`app/build.gradle.kts`):**
   - Authoritative state: `applicationId = "com.romit.doubtbubble"`, `versionCode = 25`, `versionName = "2.2.0"`, `compileSdk = 34`, `minSdk = 26`, `targetSdk = 34`.
   - Do **NOT** bump `versionCode` / `versionName` on docs-only commits or redesign review branches until preparing an actual release.
5. **Dependencies & Tooling Restraint:**
   - Kotlin `1.9.24`, AGP `8.5.2`, ViewBinding enabled (`buildFeatures { viewBinding = true }`).
   - Current dependencies: `core-ktx:1.13.1`, `appcompat:1.7.0`, `material:1.12.0`, `recyclerview:1.3.2`, `constraintlayout:2.1.4`, `dynamicanimation:1.1.0`, `exifinterface:1.3.7`.
   - Keep the app lightweight without adding Jetpack Compose or unnecessary third-party dependencies.

---

## 2. Locked Design & Behavior Contracts (Do Not Regress)

1. **Removed Experimental Voice Features:**
   - Gemini voice recording, Gemini API key rotation, `GeminiTranscriber`, `overlay_mic_target.xml`, and `SpeechRecognizer` / `MediaRecorder` dictation were **intentionally removed**. **Do NOT reintroduce them.**
2. **Three-Mode Theme System (`DoubtBubbleApp.kt`, `SessionPrefs.kt`, `SettingsActivity.kt`):**
   - `SessionPrefs.ThemeMode` supports `SYSTEM`, `LIGHT`, and `DARK` (persisted in `doubt_bubble_session_prefs` under `setting_theme_mode`).
   - `DoubtBubbleApp.onCreate()` calls `SessionPrefs.applyNightMode()` on cold start.
   - `OverlayService` MUST wrap layout inflation and `applyCardThemeColors()` using `SessionPrefs.createThemedContext(this)` so floating card/mini-bar UI always follows the selected theme.
3. **Minimal Floating Bubble & Overlays (`OverlayService.kt`, `overlay_*.xml`):**
   - Keep the compact `44dp` translucent bubble (`bg_bubble.xml`), smooth edge-snap (`200L` `ValueAnimator`), and bottom-center drag-to-close `×` target (`overlay_close_target.xml`).
   - Preserve Action Pill (`OR` / `Doubt` / `Note` / `Vault`), Capture Bar (`Sec A..D`, `+Q#`, `+ Doubt`), Radial Arc Menu (`RadialArcMenuView`), screenshot capture (`ScreenCaptureHelper`), Mini-Bar default state, Expanded Card (`⤢`), and transparent Concentric Session Dial (`CircularSessionDialView`).
4. **Main App Grouping, Clean `Copy All` & Session Header Action Menu (`DoubtRepository.kt`, `DoubtAdapter.kt`, `item_session_header.xml`):**
   - Group by Day (`Day N • EEE, MMM d, yyyy`) → collapsible Time-Session cards (timed sessions sorted above `General / No Time Set`).
   - Each session header uses **one compact action toggle icon** (`btnSessionActionToggle`) that slides open **right-to-left** in place (without growing header height) to reveal `Share All`, `Copy All`, and `More` (`PopupMenu`). State is tracked per `sectionKey` via `openActionMenuKeys`.
   - **HARD RULE — NO Auto-Prompt Header in `Copy All`:** `DoubtRepository.formatSessionForCopy(session)` MUST return plain numbered doubts only—no AI prompt headers or wrapper headers.
   - **Safe `doubts.json` Migration:** Always keep legacy loading safe and atomic writes via `doubts.json.tmp`.
5. **Dedicated Settings Screen (`SettingsActivity.kt`, `activity_settings.xml`):**
   - Full-screen Material 3 minimal Settings screen replacing the legacy modal dialog.
   - Auto-saves all switches and segmented selectors immediately (Appearance, Session Preferences, App Behaviour, Data & Storage, Device & Help).
   - Hosts JSON v2 backup export/restore SAF launchers, live private storage stats + orphan cleanup, live battery optimization status pill, Gesture Guide trigger, and dynamic app version info.
6. **Vault & Active Recall Revision (`VaultAdapter.kt`, `ReviseActivity.kt`):**
   - Preserve Vault Subject/Chapter custom colors, progress rings, bulk filing/unvaulting, and active-recall 3D swipe cards, answer curtain tap/hold peek, Got It / Still Stuck re-queueing, and confetti completion summary.

---

## 3. Pre-Edit Checklist

- [ ] Did I inspect the actual source files rather than relying on memory?
- [ ] Am I avoiding ALL local Gradle / SDK / emulator executions?
- [ ] Does my change preserve `app/fixed-debug.keystore` and `.github/workflows/android-build.yml`?
- [ ] Do all colors, surfaces, dialogs, Vault, Revision, Settings, and floating cards work cleanly in Light, Dark, and System Default modes?
- [ ] Are Gemini / experimental voice features still excluded?
- [ ] Does `Copy All` still output plain doubts without AI prompt headers?
