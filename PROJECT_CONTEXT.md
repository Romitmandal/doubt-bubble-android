# PROJECT_CONTEXT.md — DoubtBubble Architecture & Technical Reference

Complete technical reference for **`Romitmandal/doubt-bubble-android`** verified against actual source code (`versionName = "3.2.3"`, `versionCode = 41`).

> **Note on removed features:** Legacy Gemini API key rotation, `GeminiTranscriber.kt`, `overlay_mic_target.xml`, `RECORD_AUDIO` / `FOREGROUND_SERVICE_MICROPHONE`, `ReviseCardView.kt`, and `dialog_settings.xml` / `SettingsDialog.show()` were intentionally removed. Always treat `app/build.gradle.kts` and the Kotlin/XML sources as authoritative.

---

## 1. Identity, Build & CI Infrastructure

| Property | Value | Source |
|---|---|---|
| App Name | `DoubtBubble` | `settings.gradle.kts`, `strings.xml` |
| `applicationId` / `namespace` | `com.romit.doubtbubble` (debug uses `.dev` suffix) | `app/build.gradle.kts` |
| Version | `versionCode = 41`, `versionName = "3.2.3"` | `app/build.gradle.kts` |
| SDK Levels | `minSdk = 26`, `compileSdk = 34`, `targetSdk = 34` | `app/build.gradle.kts` |
| ABI Filter | `arm64-v8a` only (`ndk.abiFilters`) | `app/build.gradle.kts` |
| Minification | `release.isMinifyEnabled = false` (deferred until device-tested) | `app/build.gradle.kts` |
| Toolchain | AGP `8.5.2`, Kotlin `1.9.24`, Java/JVM `17`, Gradle `8.7` | `build.gradle.kts`, `.github/workflows/android-build.yml` |
| ViewBinding | Enabled (`buildFeatures { viewBinding = true }`) | `app/build.gradle.kts` |
| Dependencies | `core-ktx:1.13.1`, `appcompat:1.7.0`, `material:1.12.0`, `recyclerview:1.3.2`, `dynamicanimation:1.1.0`, `exifinterface:1.3.7`, `com.google.mlkit:text-recognition:16.0.1` | `app/build.gradle.kts` |
| Test Dependencies | `junit:4.13.2`, `org.json:20240303` | `app/build.gradle.kts` |
| Signing Keystore | `app/fixed-debug.keystore` (`alias: androiddebugkey`, `pass: android`) shared by `debug` and `release` | `app/build.gradle.kts` |
| CI Workflow | `.github/workflows/android-build.yml` (`Android Build & Release`, with `concurrency` guard) | `.github/workflows/android-build.yml` |
| CI Artifacts | `doubt-bubble-stable-apk` (`main`), `doubt-bubble-redesign-test-apk` (non-`main`), `unit-test-results` (always) | `.github/workflows/android-build.yml` |
| CI Release Asset | `DoubtBubble-v${versionName}.apk` under tag `v${versionName}` (`--generate-notes`, refuses `--clobber` overwrites) | `.github/workflows/android-build.yml` |

### Manifest Components (`app/src/main/AndroidManifest.xml`)
- **Permissions:** `INTERNET`, `SYSTEM_ALERT_WINDOW`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. *(No `RECORD_AUDIO` or `FOREGROUND_SERVICE_MICROPHONE`.)*
- **Auto Backup Rules:** `android:fullBackupContent="@xml/backup_rules"` and `android:dataExtractionRules="@xml/data_extraction_rules"` exclude `McpBridgePrefs.xml` (local auth token) from cloud backup and device transfer.
- **`DoubtBubbleApp`:** Custom `Application` calling `SessionPrefs.applyNightMode()` on cold start.
- **`MainActivity`:** Dashboard (`Recent` & `Vault` tabs), `launchMode="singleTop"`, `exported="true"`.
- **`SettingsActivity`:** Dedicated full-screen Material 3 Settings screen (`exported="false"`).
- **`ReviseActivity`:** Active-recall flashcard review screen (`exported="false"`).
- **`TrashActivity`:** Soft-deleted items restore/permanent-delete screen (`exported="false"`).
- **`OverlayService`:** Floating overlay foreground service (`exported="false"`, `foregroundServiceType="mediaProjection|specialUse"`).
- **`McpBridgeService`:** Local MCP loopback foreground service (`exported="false"`, `foregroundServiceType="dataSync"`). *(Note: Android 15 `onTimeout(startId, fgsType)` override requires `compileSdk >= 35`.)*
- **`FileProvider`:** `${applicationId}.fileprovider` for sharing captured screenshots safely.

---

## 2. File-by-File Architecture Map

### Kotlin Sources (`app/src/main/java/com/romit/doubtbubble/`)

| File | Responsibility |
|---|---|
| `DoubtBubbleApp.kt` | Cold-start theme initialization via `SessionPrefs.getInstance(this).applyNightMode()`. |
| `model/DoubtItem.kt` | Immutable doubt/note/screenshot model (`SKIPPED_OR`, `DOUBT`, `NOTE`), session metadata, Vault links, normalized tags, `solutionText`, `attachmentPaths`, `ocrText`, and soft-delete fields. |
| `model/VaultModels.kt` | `VaultSubject` (name, custom accent color hex, sortOrder) and `VaultChapter`. |
| `model/RichTextDocument.kt` & `model/RichTextMarkup.kt` | Portable rich-text formatting model, serializer, and plain-text stripper. |
| `data/AppExecutors.kt` | App-scoped daemon thread pools (`backupExecutor`, `imageImportExecutor`, `ioExecutor`) surviving Activity rotation/destroy. |
| `data/AtomicJsonStore.kt` | Atomic JSON file writer (`.tmp` write + rollback-safe rename). |
| `data/RepoLock.kt` | Shared lock object coordinating repository metadata mutations. |
| `data/DoubtJsonCodec.kt` | JSON serialization/deserialization and legacy migration for `doubts.json`. |
| `data/BackupArchiveManager.kt` | Portable v3 `.zip` backup export/import bundling metadata + captured media & attachments. |
| `data/DoubtRepository.kt` | Thread-safe singleton managing `filesDir/doubts.json`, Trash soft-delete/restore/purge, day/session grouping, plain `Copy All`, `referencedMediaCanonicalPathsLocked()`, CoW image path helpers (`isImagePathShared`, `replaceImagePathIfMatches`), storage stats, orphan cleanup, and age-based purge. |
| `data/VaultRepository.kt` | Thread-safe singleton managing Subjects/Chapters, custom colors, and sorting. |
| `data/SessionPrefs.kt` | Singleton wrapping `doubt_bubble_session_prefs`: base theme, accent color, legacy `ThemeMode`, `applyNightMode()`, `createThemedContext(base)`, active session, `QuickDuration`, `AutoDeleteMode`, `askToClearAfterCopyAll`, and chapter sort order. |
| `data/McpBridgePrefs.kt` | `SharedPreferences` (`McpBridgePrefs.xml`, excluded from Auto Backup) storing MCP Bridge port/token settings. |
| `service/OverlayService.kt` | Foreground service (`mediaProjection|specialUse`) managing Floating Bubble, Action Pill, Capture Bar, Radial Arc Menu, live-themed Mini-Bar & Expanded Card (including drag pills & timer icon), Close Target, and Concentric Session Dial. |
| `service/RadialArcMenuView.kt` | Hold-and-drag radial action wheel overlay. |
| `service/ScreenCaptureHelper.kt` | `MediaProjection` private screenshot capture helper. |
| `service/OcrHelper.kt` | Offline ML Kit text recognition helper (recycles bitmap inside `Task` `addOnCompleteListener`). |
| `service/McpBridgeService.kt`, `McpHttpServer.kt`, `McpSocketServer.kt` | Optional local loopback MCP bridge service with immediate socket close and background teardown. |
| `ui/AppThemeManager.kt` | Central palette engine (`Midnight Slate`, `Obsidian`, `Warm Dark`, `Paper Light`), WCAG `contrastInkFor()`, icon tile tinting, dialog/sheet styling, and window chrome helpers. |
| `ui/ImageDecodeHelper.kt` | Centralized EXIF-aware bitmap sampler (handles 90/180/270 rotation, H/V flip, transpose, transverse). |
| `ui/MainActivity.kt` | Dashboard: Bubble status card, active session pace bar, circular-reveal Search, category & tag filters, `Recent`/`Vault` segmented tabs, `GhostJumpRailView`, bulk multi-select bar, Trash link, Undo bar, Extended FAB, and Confetti overlay. |
| `ui/SettingsActivity.kt` | Auto-saving full-screen Settings: Base Theme + Accent picker, Session Preferences, App Behaviour, v3 `.zip` Data & Storage (async stats, orphan cleanup, OCR stats), MCP Bridge controls, Battery status pill, and Gesture Guide trigger. |
| `ui/SettingsDialog.kt` | Provides dynamically themed `showGestureGuideDialog(context)`. |
| `ui/DoubtAdapter.kt` | `ListAdapter` + `DiffUtil` for `DayHeader`, compact `SessionHeader` (right-to-left sliding action pill), and `DoubtRow` cards with async LRU thumbnail decoding via `ImageDecodeHelper`. |
| `ui/VaultAdapter.kt` | Subject & Chapter hierarchy cards with custom colors and animated `ProgressRingView`. |
| `ui/TrashActivity.kt` & `ui/TrashAdapter.kt` | Dedicated Trash bin UI with restore and permanent delete controls. |
| `ui/ReviseActivity.kt` | Horizontal `RecyclerView` + `PagerSnapHelper` active-recall flashcards with zoomable images, Doubt/Solution bottom sheets, `QuickTagLadderOverlay`, `Got It!` / `Still Stuck` (`notifyItemMoved`), and confetti completion summary. |
| `ui/CircularSessionDialView.kt` & `ui/SessionDialDialog.kt` | Transparent concentric Hour/Minute/`AM`/`PM` floating session dial. |
| `ui/ImageViewerDialog.kt`, `ZoomableImageView.kt`, `CropOverlayView.kt` | Fullscreen zoomable viewer with async initial decode, rotate, crop (post-write CoW swap + `.jpg` consistency + multi-touch `pointerId` tracking), edit note, share, and lifecycle-safe dialog dismissal. |
| `ui/QuickTagLadderOverlay.kt` | Floating cascading top-left Quick-Tag menu triggered by 0.5s hold in Viewer and Revise. |
| `ui/RichTextEditorController.kt`, `SolutionTextFormatter.kt`, `SymbolsStripView.kt` | Live WYSIWYG rich-text editor, formatted renderer, and math/science symbols strip. |
| `ui/DoubtEditorDialogs.kt`, `DoubtShareHelper.kt`, `VaultDialogs.kt`, `DoubtSwipeCallback.kt` | Add/edit/tag dialogs, sharing (`ClipData.newUri`, stripped solution text, missing-image warnings), Vault pickers, and swipe-to-solve/vault callbacks with immediate target-state dispatch. |
| `ui/GhostJumpRailView.kt` | Fast vertical jump rail for navigating long day/session lists. |
| `ui/MotionTokens.kt`, `BounceEdgeEffectFactory.kt`, `ConfettiBurstView.kt`, `ProgressRingView.kt`, `RollingCounterView.kt`, `DialTickSound.kt` | Shared spring physics, effects, counters, and haptics/audio polish. |

### Key Layouts & Resources (`app/src/main/res/`)

| Resource | Responsibility |
|---|---|
| `values/colors.xml` & `values-night/colors.xml` | Base light/dark XML tokens (paired with runtime `AppThemeManager` palettes). |
| `values/themes.xml` & `values-night/themes.xml` | Material 3 `DayNight.NoActionBar` theme, tonal chip styles, switch & dialog themes. |
| `xml/backup_rules.xml` & `xml/data_extraction_rules.xml` | Excludes `McpBridgePrefs.xml` from Android cloud backup and device transfer. |
| `xml/file_paths.xml` | `FileProvider` shared path declarations for screenshots and attachments. |
| `layout/activity_main.xml` & `layout-land/activity_main.xml` | Portrait and landscape Dashboard layouts with Bubble/Session header, filters, `Recent`/`Vault` lists, `GhostJumpRailView`, bulk bar, and Undo bar. |
| `layout/activity_settings.xml` | Grouped M3 card Settings screen with base theme/accent selectors, tagged icon tiles for dynamic theming, storage/OCR/MCP cards, battery pill, and Gesture Guide row. |
| `layout/activity_revise.xml` | Active recall screen with progress track, horizontal pager, edge arrows, actions, and completion summary. |
| `layout/activity_trash.xml` & `layout/item_trash.xml` | Trash list screen and row card. |
| `layout/dialog_image_viewer.xml` & `layout/dialog_gesture_guide.xml` | Fullscreen image viewer and gesture guide layouts. |
| `layout/item_session_header.xml`, `item_day_header.xml`, `item_doubt.xml` | Main dashboard list item templates. |
| `layout/item_vault_subject.xml`, `item_vault_chapter.xml`, `item_vault_picker_row.xml` | Vault hierarchy and picker item templates. |
| `layout/overlay_*.xml` | Floating Bubble, Action Pill, Capture Bar, Mini-Bar/Expanded Card, Close Target, and transparent Session Dial. |

---

## 3. Core Data & Behavior Contracts

- **WCAG Theme Contrast:** `AppThemeManager.contrastInkFor()` compares actual contrast ratios against `#111318` vs `#FFFFFF` across all 4 base themes and accent colors.
- **Clean `Copy All`:** `DoubtRepository.formatSessionForCopy(session)` outputs plain numbered doubts only—never AI prompt headers.
- **Vault Safety:** Auto-delete (`3 days` / `7 days`) only purges unvaulted doubts; vaulted items are always preserved.
- **Safe Storage & Backup:** `RepoLock` guards metadata commits only (file staging/unpacking/copying run outside the lock). `AtomicJsonStore` uses atomic `.tmp` writes with rollback guards. `referencedMediaCanonicalPathsLocked()` tracks both `imagePath` and `attachmentPaths` while ignoring `.tmp` files.
- **CI Release Safety:** `.github/workflows/android-build.yml` verifies package, app label, `aapt2` version outputs, pinned signing certificate, and latest-release compatibility, and refuses `--clobber` overwrites on existing stable tags.
