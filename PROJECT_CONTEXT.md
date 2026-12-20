# PROJECT_CONTEXT.md — DoubtBubble Architecture & Technical Reference

Complete technical reference for **`Romitmandal/doubt-bubble-android`** verified against actual source code (`versionName = "2.3.0"`, `versionCode = 26`).

> **Note on removed features:** Legacy Gemini API key rotation, `GeminiTranscriber.kt`, `overlay_mic_target.xml`, and experimental voice dictation were intentionally removed. Always treat `app/build.gradle.kts` and the Kotlin/XML sources as authoritative.

---

## 1. Identity, Build & CI Infrastructure

| Property | Value | Source |
|---|---|---|
| App Name | `DoubtBubble` | `settings.gradle.kts`, `strings.xml` |
| `applicationId` / `namespace` | `com.romit.doubtbubble` | `app/build.gradle.kts` |
| Version | `versionCode = 26`, `versionName = "2.3.0"` | `app/build.gradle.kts` |
| SDK Levels | `minSdk = 26`, `compileSdk = 34`, `targetSdk = 34` | `app/build.gradle.kts` |
| Toolchain | AGP `8.5.2`, Kotlin `1.9.24`, Java/JVM `17`, Gradle `8.7` | `build.gradle.kts`, `.github/workflows/android-build.yml` |
| ViewBinding | Enabled (`buildFeatures { viewBinding = true }`) | `app/build.gradle.kts` |
| Dependencies | `core-ktx:1.13.1`, `appcompat:1.7.0`, `material:1.12.0`, `recyclerview:1.3.2`, `constraintlayout:2.1.4`, `dynamicanimation:1.1.0`, `exifinterface:1.3.7` | `app/build.gradle.kts` |
| Signing Keystore | `app/fixed-debug.keystore` (`alias: androiddebugkey`, `pass: android`) | `app/build.gradle.kts` |
| CI Workflow | `.github/workflows/android-build.yml` (`Android Debug Build`) | `.github/workflows/android-build.yml` |
| CI Output Artifact | `doubt-bubble-debug-apk` (`app/build/outputs/apk/debug/app-debug.apk`) | `.github/workflows/android-build.yml` |
| CI GitHub Release Asset | `DoubtBubble-debug.apk` under tag `v${versionName}` | `.github/workflows/android-build.yml` |

### Manifest Components (`app/src/main/AndroidManifest.xml`)
- **`DoubtBubbleApp`:** Custom `Application` calling `SessionPrefs.applyNightMode()` on cold start so every screen immediately renders in the saved `ThemeMode` (`SYSTEM`, `LIGHT`, or `DARK`).
- **`MainActivity`:** Dashboard (`Recent` & `Vault` tabs), `launchMode="singleTop"`, `exported="true"`.
- **`SettingsActivity`:** Dedicated full-screen Material 3 Settings screen (`exported="false"`).
- **`ReviseActivity`:** Active-recall flashcard review screen (`exported="false"`).
- **`OverlayService`:** Floating overlay foreground service (`exported="false"`, `foregroundServiceType="mediaProjection|microphone|specialUse"`). *(Note: `RECORD_AUDIO` / `FOREGROUND_SERVICE_MICROPHONE` declarations and `startForegroundCompat` checks remain from prior FGS compatibility; no audio recording runs in the app.)*
- **`FileProvider`:** `${applicationId}.fileprovider` for sharing captured screenshots safely.

---

## 2. File-by-File Architecture Map

### Kotlin Sources (`app/src/main/java/com/romit/doubtbubble/`)

| File | Responsibility |
|---|---|
| `DoubtBubbleApp.kt` | Cold-start theme initialization via `SessionPrefs.getInstance(this).applyNightMode()`. |
| `model/DoubtItem.kt` | Immutable doubt/note/screenshot model with categories (`SKIPPED_OR`, `DOUBT`, `NOTE`), optional session metadata, Vault links, and normalized tags. |
| `model/VaultModels.kt` | `VaultSubject` (name, custom accent color hex, sortOrder) and `VaultChapter`. |
| `data/DoubtRepository.kt` | Thread-safe singleton managing `filesDir/doubts.json` (atomic writes via `.tmp`), safe migration, day/session grouping, plain `Copy All`, v2 JSON backup/restore (`BackupImportResult`), storage stats (`StorageStats`), orphan capture cleanup, and age-based purge. |
| `data/VaultRepository.kt` | Thread-safe singleton managing Subjects/Chapters, custom colors, and sorting. |
| `data/SessionPrefs.kt` | Singleton wrapping `doubt_bubble_session_prefs`: `ThemeMode` (`SYSTEM`, `LIGHT`, `DARK`), `applyNightMode()`, `createThemedContext(base)`, active locked session, 1-time prompt suppression, `QuickDuration`, `AutoDeleteMode`, `askToClearAfterCopyAll`, and chapter sort order. |
| `service/OverlayService.kt` | Foreground service managing Floating Bubble, Action Pill (`OR`/`Doubt`/`Note`/`Vault`), Capture Bar (`Sec A..D`, `+Q#`, `+ Doubt`), Radial Arc Menu, Mini-Bar & Expanded Card (live-themed via `createThemedContext` + `applyCardThemeColors()`), Close Target, and Concentric Session Dial. |
| `service/RadialArcMenuView.kt` | Hold-and-drag radial action wheel overlay. |
| `service/ScreenCaptureHelper.kt` | `MediaProjection` private screenshot capture helper. |
| `ui/MainActivity.kt` | Dashboard: Bubble status card, active session pace bar, circular-reveal Search, category & tag filters, Smart Organize strip, `Recent`/`Vault` segmented tabs, bulk multi-select bar, Undo bar, Extended FAB, and Confetti overlay. |
| `ui/SettingsActivity.kt` | Auto-saving full-screen Settings: Appearance (theme segmented pill), Session Preferences, App Behaviour, Data & Storage (SAF JSON backup/restore + storage stats + orphan cleanup), and Device & Help (live battery status pill, Gesture Guide, dynamic version info). |
| `ui/SettingsDialog.kt` | Retains `showGestureGuideDialog(context)` (plus legacy `show()` helper kept for reference; `MainActivity` launches `SettingsActivity`). |
| `ui/DoubtAdapter.kt` | `ListAdapter` + `DiffUtil` for `DayHeader`, compact `SessionHeader` (single toggle icon sliding open right-to-left to reveal `Share All`, `Copy All`, `More` without height growth, tracked via `openActionMenuKeys`), and `DoubtRow` cards with async LRU thumbnail decoding. |
| `ui/VaultAdapter.kt` | Subject cards (inset rounded accent pill bar) and Chapter cards (subject-color-tinted folder icon tile) with animated `ProgressRingView`. |
| `ui/ReviseActivity.kt` & `ui/ReviseCardView.kt` | 3D-tilt active recall flashcard deck with frosted answer curtain (tap/hold peek), zoomable image preview, `Got It!` / `Still Stuck` re-queueing, rounded progress bar, and confetti summary. |
| `ui/CircularSessionDialView.kt` & `ui/SessionDialDialog.kt` | Transparent concentric Hour/Minute/`AM`/`PM` floating session dial. |
| `ui/ImageViewerDialog.kt`, `ZoomableImageView.kt`, `CropOverlayView.kt` | Fullscreen zoomable viewer with rotate, crop, edit note, and share. |
| `ui/DoubtEditorDialogs.kt`, `DoubtShareHelper.kt`, `VaultDialogs.kt`, `DoubtSwipeCallback.kt` | Add/edit/tag dialogs, sharing & backup dialog, Vault pickers/bottom sheets, swipe-to-solve/vault callbacks. |
| `ui/MotionTokens.kt`, `BounceEdgeEffectFactory.kt`, `ConfettiBurstView.kt`, `ProgressRingView.kt`, `RollingCounterView.kt`, `DialTickSound.kt` | Shared spring physics, effects, counters, and haptics/audio polish. |

### Key Layouts & Resources (`app/src/main/res/`)

| Resource | Responsibility |
|---|---|
| `values/colors.xml` & `values-night/colors.xml` | Intentional Light ("Crisp Warm Paper") & Dark ("Quiet Obsidian Slate") palettes with full token parity. |
| `values/themes.xml` & `values-night/themes.xml` | Material 3 `DayNight.NoActionBar` theme, tonal borderless chip styles, switch & dialog themes. |
| `layout/activity_main.xml` | Dashboard with unified Bubble + Session card, borderless tonal segmented switch, filters, Smart Organize strip, `Recent`/`Vault` RecyclerViews, bulk bar, and Undo bar. |
| `layout/activity_settings.xml` | Grouped M3 card Settings screen with instant-save switches, segmented selectors, storage cleanup, live battery status pill, and Gesture Guide row. |
| `layout/item_session_header.xml` | Compact fixed-height session header with vector icon tile, title + inline meta, right-to-left sliding action pill (`Share All`, `Copy All`, `More`), toggle icon, and chevron. |
| `layout/item_doubt.xml` | Clean doubt/screenshot card with semantic pill badges, solved checkbox/selection circle, thumbnail, note preview, and footer actions. |
| `layout/item_vault_subject.xml` & `item_vault_chapter.xml` | Vault hierarchy cards with inset rounded accent pill, tinted folder icon tile, and `ProgressRingView`. |
| `layout/activity_revise.xml` | Active recall screen with rounded capsule progress track, flashcard area, frosted curtain, outcome pills, and completion summary. |
| `layout/overlay_*.xml` | Floating Bubble, Action Pill, Capture Bar, Mini-Bar/Expanded Card, Close Target, and transparent Session Dial. |

---

## 3. Core Data & Behavior Contracts

- **3-Mode Theme Persistence:** `SessionPrefs.themeMode` stores `system` / `light` / `dark` under `setting_theme_mode` in `doubt_bubble_session_prefs`. `DoubtBubbleApp` applies it on cold start; `OverlayService` wraps card inflation and live color updates via `SessionPrefs.createThemedContext(this)`.
- **Clean `Copy All`:** `DoubtRepository.formatSessionForCopy(session)` outputs plain numbered doubts only—never AI prompt headers.
- **Vault Safety:** Auto-delete (`3 days` / `7 days`) only purges unvaulted doubts; vaulted items are always preserved.
- **Safe Storage & Backup:** `doubts.json` uses atomic `.tmp` writes; backup v2 JSON export/import handles deduplication cleanly and returns `BackupImportResult(importedDoubts, importedSubjects, importedChapters, skippedDuplicates)`.
