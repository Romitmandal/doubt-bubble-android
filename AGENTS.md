# AGENTS.md — AI Coding Agent Handoff & Rules

Read this file **and** [`PROJECT_CONTEXT.md`](PROJECT_CONTEXT.md) before modifying any code in `Romitmandal/doubt-bubble-android`.

---

## 1. Hard Infrastructure & Workflow Rules

1. **ZERO Local Execution on User's Phone:**
   - **NEVER** run `./gradlew`, `gradle`, Android SDK tools, `adb`, or heavy builds locally on the user's phone (no PC/laptop is available).
   - Official compilation, unit tests, packaging, and APK release happen on **GitHub Actions** via `.github/workflows/android-build.yml`.
2. **CI Workflow & Artifacts (`.github/workflows/android-build.yml`):**
   - Workflow name: **`Android Build & Release`**. Triggers on `push` to `main` and `workflow_dispatch`.
   - Uses a `concurrency` group (`cancel-in-progress: false`) so parallel runs do not collide.
   - On `main`: runs `gradle testDebugUnitTest assembleRelease --no-daemon --stacktrace` on `ubuntu-latest` (JDK 17 Temurin, Gradle 8.7), uploads **`doubt-bubble-stable-apk`** (`app-release.apk`), verifies package/label/`aapt2` version/pinned SHA-256 cert against the latest published release, refuses `--clobber` overwrites on an existing tag, and creates GitHub Release `v${versionName}` with asset **`DoubtBubble-v${versionName}.apk`** and `--generate-notes`.
   - On non-`main` branches: runs `gradle testDebugUnitTest assembleDebug --no-daemon --stacktrace` (with `applicationIdSuffix = ".dev"`) and uploads **`doubt-bubble-redesign-test-apk`** (`app-debug.apk`).
   - Always uploads **`unit-test-results`** (`app/build/test-results/testDebugUnitTest/`).
   - For **documentation-only commits** on `main`, include `[skip ci]` in the commit message so CI does not run unnecessarily.
3. **Permanent Signing (`app/fixed-debug.keystore`):**
   - `app/build.gradle.kts` configures `signingConfigs.getByName("debug")` to use `app/fixed-debug.keystore` (`storePassword = "android"`, `keyAlias = "androiddebugkey"`, `keyPassword = "android"`), shared by both `debug` and `release` build types.
   - **NEVER** delete `app/fixed-debug.keystore`, revert to ephemeral runner keystores, or add GitHub Secrets decode steps—doing so causes `"App not installed as package conflicts with an existing package"` errors and forces uninstalling (wiping local `doubts.json`).
4. **Versioning & ABI (`app/build.gradle.kts`):**
   - Authoritative state: `applicationId = "com.romit.doubtbubble"`, `versionCode = 41`, `versionName = "3.2.3"`, `compileSdk = 34`, `minSdk = 26`, `targetSdk = 34`, `debug.applicationIdSuffix = ".dev"`.
   - **ABI Filter:** `ndk.abiFilters += listOf("arm64-v8a")` — APK targets 64-bit ARM devices only (reduces APK size with ML Kit native libs).
   - `release.isMinifyEnabled` is intentionally `false` until R8 keep rules are validated on device.
   - Do **NOT** bump `versionCode` / `versionName` on docs-only commits or review/fix branches until preparing an actual release.
5. **Dependencies & Tooling Restraint:**
   - Kotlin `1.9.24`, AGP `8.5.2`, ViewBinding enabled (`buildFeatures { viewBinding = true }`).
   - Current dependencies: `core-ktx:1.13.1`, `appcompat:1.7.0`, `material:1.12.0`, `recyclerview:1.3.2`, `dynamicanimation:1.1.0`, `exifinterface:1.3.7`, `com.google.mlkit:text-recognition:16.0.1` (plus `junit:4.13.2` and `org.json:20240303` for unit tests).
   - Unused `constraintlayout` was removed; keep the app lightweight without adding Jetpack Compose or unnecessary third-party dependencies.

---

## 2. Locked Design & Behavior Contracts (Do Not Regress)

1. **Removed Experimental Voice Features:**
   - Gemini voice recording, Gemini API key rotation, `GeminiTranscriber`, `overlay_mic_target.xml`, `RECORD_AUDIO`, `FOREGROUND_SERVICE_MICROPHONE`, and `SpeechRecognizer` / `MediaRecorder` dictation were **intentionally removed**. **Do NOT reintroduce them.**
2. **Base Theme & Accent System (`DoubtBubbleApp.kt`, `SessionPrefs.kt`, `AppThemeManager.kt`, `SettingsActivity.kt`):**
   - `AppThemeManager` drives 4 base themes (`Midnight Slate`, `Obsidian`, `Warm Dark`, `Paper Light`) + accent colors across Activities, dialogs, Vault, Revise, Trash, Settings, and floating overlays.
   - `AppThemeManager.contrastInkFor()` compares WCAG contrast ratios against `#111318` vs `#FFFFFF`.
   - `DoubtBubbleApp.onCreate()` calls `SessionPrefs.applyNightMode()` on cold start.
   - `OverlayService` MUST wrap layout inflation and `applyCardThemeColors()` using themed context so floating card/mini-bar UI always follows the selected palette (including drag pills and timer icon).
3. **Minimal Floating Bubble & Overlays (`OverlayService.kt`, `overlay_*.xml`):**
   - Keep the compact translucent bubble (`bg_bubble.xml`), smooth edge-snap, and bottom-center drag-to-close `×` target (`overlay_close_target.xml`).
   - Preserve Action Pill (`OR` / `Doubt` / `Note` / `Vault`), Capture Bar (`Sec A..D`, `+Q#`, `+ Doubt`), Radial Arc Menu (`RadialArcMenuView`), screenshot capture (`ScreenCaptureHelper`), Mini-Bar default state, Expanded Card (`⤢`), and transparent Concentric Session Dial (`CircularSessionDialView`).
4. **Main App Grouping, Clean `Copy All` & Session Header Action Menu (`DoubtRepository.kt`, `DoubtAdapter.kt`, `item_session_header.xml`):**
   - Group by Day (`Day N • EEE, MMM d, yyyy`) → collapsible Time-Session cards (timed sessions sorted above `General / No Time Set`).
   - Each session header uses **one compact action toggle icon** (`btnSessionActionToggle`) that slides open **right-to-left** in place (without growing header height) to reveal `Share All`, `Copy All`, and `More` (`PopupMenu`). State is tracked per `sectionKey` via `openActionMenuKeys`.
   - **HARD RULE — NO Auto-Prompt Header in `Copy All`:** `DoubtRepository.formatSessionForCopy(session)` MUST return plain numbered doubts only—no AI prompt headers or wrapper headers.
   - **Safe Persistence & Media:** Keep `RepoLock` + `AtomicJsonStore` atomic writes (`.tmp`), EXIF-aware decoding (`ImageDecodeHelper`), app-scoped executors (`AppExecutors`), and CoW path swaps only after write success.
5. **Dedicated Settings Screen (`SettingsActivity.kt`, `activity_settings.xml`):**
   - Full-screen Material 3 minimal Settings screen (legacy `dialog_settings.xml` / `SettingsDialog.show()` removed; `SettingsDialog` retains `showGestureGuideDialog()`).
   - Auto-saves all switches and theme/session selectors immediately; hosts v3 `.zip` backup export/restore, async storage stats + orphan cleanup, OCR stats, MCP Bridge controls, live battery optimization status pill, Gesture Guide trigger, and dynamic version info.
6. **Vault, Trash, Viewer & Active Recall (`VaultAdapter.kt`, `TrashActivity.kt`, `ImageViewerDialog.kt`, `ReviseActivity.kt`):**
   - Preserve Vault Subject/Chapter custom colors, progress rings, bulk filing/unvaulting, Trash restore/purge, zoom/rotate/crop viewer with 0.5s top-left `QuickTagLadderOverlay`, and active-recall pager with `Got It!` / `Still Stuck` re-queueing and confetti summary.
7. **Backup Security (`backup_rules.xml`, `data_extraction_rules.xml`):**
   - Keep `McpBridgePrefs.xml` (local MCP auth token) excluded from Android Auto Backup and device-to-device transfer.

---

## 3. Pre-Edit Checklist

- [ ] Did I inspect the actual source files rather than relying on memory?
- [ ] Am I preserving `app/fixed-debug.keystore` and `.github/workflows/android-build.yml` safety gates?
- [ ] Do all colors, surfaces, dialogs, Vault, Trash, Revision, Settings, and floating cards work cleanly across `Midnight Slate`, `Obsidian`, `Warm Dark`, and `Paper Light`?
- [ ] Are Gemini / experimental voice / `RECORD_AUDIO` features still excluded?
- [ ] Does `Copy All` still output plain doubts without AI prompt headers?
- [ ] Are `McpBridgePrefs.xml` excluded from Auto Backup rules and `DoubtRepository` writes kept atomic?
