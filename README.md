# DoubtBubble (`com.romit.doubtbubble`)

Lightweight, offline-first Android app (Kotlin, XML, ViewBinding, Material Design 3) for capturing MCQ doubts, notes, and screenshots over quiz websites and study apps via a floating overlay, Subject/Chapter Vault, Trash bin, on-device OCR, local MCP Bridge, and Active Recall revision deck.

- **Current Version:** `3.2.3` (`versionCode = 41`)
- **Min / Target SDK:** Android 8.0 (`minSdk = 26`) → Android 14 (`targetSdk = 34`)
- **ABI Support:** `arm64-v8a` only (`ndk.abiFilters`) — keeps APK size small for modern 64-bit ARM devices (ML Kit native libs)
- **Themes:** **Base Theme** (`Midnight Slate`, `Obsidian`, `Warm Dark`, `Paper Light`) + **Accent Color** picker via [`AppThemeManager`](app/src/main/java/com/romit/doubtbubble/ui/AppThemeManager.kt), synced across screens, dialogs, Vault, Revise, and floating overlays
- **Storage:** 100% local (`doubts.json`, `vault.json`, private captures + attachments, `SharedPreferences`), zero accounts or forced backend. Auto-backup rules exclude `McpBridgePrefs.xml` (local auth token).

---

## Core Features

### 1. Floating Overlay & Quick Capture
- **Floating Bubble:** Compact translucent circle (`bg_bubble.xml`) that snaps to the nearest screen edge and drags to bottom `×` to stop.
- **Instant Actions & Radial Arc Wheel:** Double-tap for instant OR screenshot, single-tap for the Action Pill (`OR` / `Doubt` / `Note` / `Vault`), or hold + drag to use the Radial Arc Menu.
- **Capture Bar:** Post-capture bar with one-tap `Sec A..D`, `+Q#`, and `+ Doubt` note tagging.
- **Mini-Bar & Expanded Card:** Theme-aware floating text capture card with optional title, persistent drafts, and Session Time Strip.
- **Concentric Circular Session Dial:** Transparent floating clock overlay (`START` → `END`, hour/minute rings, `AM`/`PM` pill, optional `+ Label`).

### 2. Clean Dashboard, Trash & Expandable Session Actions
- **Day & Collapsible Session Cards:** Doubts are grouped chronologically by Day and collapsible Time-Session cards, with search, category filters (`All`, `Skipped (OR)`, `Doubts`, `Solved`), custom tag filtering, and Ghost Jump Rail (`GhostJumpRailView`).
- **Compact Session Action Menu:** Each session header displays one compact toggle icon that slides open right-to-left inside the same row height to reveal **Share All**, **Copy All**, and **More** options.
- **Multi-Select Bulk Actions, Trash & Undo:** Long-press any card to enter selection mode for bulk Move, Vault/Unvault, Tag, Solved, Share, or Delete. Deleted items move safely to **Trash** (`TrashActivity`) with restore/empty support, backed by a floating Undo bar.
- **Clean `Copy All`:** Copies only plain numbered doubts—zero auto-prompt headers.
- **On-Device OCR (`OcrHelper`):** Optional ML Kit text recognition (`text-recognition:16.0.1`) for indexing captured screenshots offline.
- **Rich Text & Symbols:** Live WYSIWYG formatting (`RichTextDocument`, `RichTextMarkup`, `RichTextEditorController`) plus math/science quick symbols strip (`SymbolsStripView`).

### 3. Subject Vault, Fullscreen Viewer & Active Recall Revise Mode
- **Hierarchical Vault:** Organize permanent doubts & notes inside custom-colored **Subjects → Chapters** with animated progress rings, immune to auto-delete.
- **Fullscreen Viewer (`ImageViewerDialog`):** Pinch-to-zoom, 90° rotate, crop (`CropOverlayView`), edit note/solution, share, and 0.5s top-left hold Quick-Tag Ladder (`QuickTagLadderOverlay`). EXIF-aware decoding is centralized in `ImageDecodeHelper`.
- **Active Recall (`ReviseActivity`):** Horizontal pager flashcards with zoomable screenshots, Doubt/Solution bottom sheets, `Got It!` / `Still Stuck` re-queueing, quick-tag ladder, rounded progress bar, and confetti completion summary.

### 4. Dedicated Settings Screen (`SettingsActivity`)
- Full-screen Material 3 minimal Settings with instant auto-save:
  - **Appearance:** Base theme (`Midnight Slate`, `Obsidian`, `Warm Dark`, `Paper Light`) & accent color selector.
  - **Session Preferences:** Auto session prompt toggle & default quick duration (`Ask`, `30 min`, `1 hr`).
  - **App Behaviour:** Clear prompt after Copy All & auto-delete (`Off`, `3 days`, `7 days`, Vault-safe).
  - **Data & Storage:** Portable **v3 `.zip` backup** export/restore (including media restoration, plus legacy JSON import), live private storage stats (including attachments), orphan cleanup, and batch OCR status.
  - **Local MCP Bridge (`McpBridgeService`):** Optional foreground `dataSync` loopback HTTP/socket bridge with regenerable token (excluded from Android Auto Backup).
  - **Device & Help:** Live battery optimization status pill & action, Gesture & Shortcut Guide, Trash shortcut, and app version info.

> *Note: Earlier experimental Gemini voice recording/transcription features were intentionally removed and are not part of the app.*

---

## Build & Release Infrastructure

> **Zero local Android SDK / Gradle builds on device:** All official builds and releases run on **GitHub Actions** (`.github/workflows/android-build.yml`).

- **Workflow (`Android Build & Release`):**
  - Runs `gradle testDebugUnitTest assembleRelease --no-daemon --stacktrace` on `main` (uploads artifact **`doubt-bubble-stable-apk`** and publishes **`DoubtBubble-v${versionName}.apk`** on a new GitHub Release with `--generate-notes`, refusing `--clobber` overwrites on existing tags).
  - Runs `gradle testDebugUnitTest assembleDebug --no-daemon --stacktrace` on non-`main` branches (`.dev` `applicationIdSuffix`, uploads artifact **`doubt-bubble-redesign-test-apk`**).
  - Uploads JUnit results as **`unit-test-results`** on every run.
  - Verifies package name, app label, `aapt2` version outputs, pinned signing certificate SHA-256, and compatibility against the latest published release before publishing.
- **Permanent Signing:** `app/build.gradle.kts` signs both `debug` and `release` builds with `app/fixed-debug.keystore` (`signingConfigs.debug`) to guarantee seamless in-place updates without losing local data.

---

## Documentation

- [`AGENTS.md`](AGENTS.md) — Strict workflow rules, locked UI/UX contracts, and pre-edit checklist.
- [`PROJECT_CONTEXT.md`](PROJECT_CONTEXT.md) — Detailed architecture map, data schemas, and component reference.
