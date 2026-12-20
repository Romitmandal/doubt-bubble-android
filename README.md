# DoubtBubble (`com.romit.doubtbubble`)

Lightweight, offline-first Android app (Kotlin, XML, ViewBinding, Material Design 3) for capturing MCQ doubts, notes, and screenshots over quiz websites and study apps via a floating overlay, Subject/Chapter Vault, and Active Recall revision deck.

- **Current Version:** `2.3.0` (`versionCode = 26`)
- **Min / Target SDK:** Android 8.0 (`minSdk = 26`) → Android 14 (`targetSdk = 34`)
- **Theme Modes:** **System Default**, **Light**, and **Dark** (persisted across restarts and synced across floating overlay card & mini-bar)
- **Storage:** 100% local (`doubts.json`, `vault.json`, private captures + `SharedPreferences`), zero accounts or forced backend

---

## Core Features

### 1. Floating Overlay & Quick Capture
- **Floating Bubble:** Compact `44dp` translucent circle (`bg_bubble.xml`) that snaps to the nearest screen edge and drags to bottom `×` to stop.
- **Instant Actions & Radial Arc Wheel:** Double-tap for instant OR screenshot, single-tap for the dark-glass Action Pill (`OR` / `Doubt` / `Note` / `Vault`), or hold + drag to use the Radial Arc Menu.
- **Capture Bar:** Post-capture dark-glass bar with one-tap `Sec A..D`, `+Q#`, and `+ Doubt` note tagging.
- **Mini-Bar & Expanded Card:** Theme-aware floating text capture card with optional title, persistent drafts, and Session Time Strip.
- **Concentric Circular Session Dial:** Transparent floating clock overlay (`START` → `END`, hour/minute rings, `AM`/`PM` pill, optional `+ Label`).

### 2. Clean Dashboard & Expandable Session Actions
- **Day & Collapsible Session Cards:** Doubts are grouped chronologically by Day and collapsible Time-Session cards, with search, category filters (`All`, `Skipped (OR)`, `Doubts`, `Solved`), custom tag filtering, and dismissible Smart Organize strip.
- **Compact Session Action Menu:** Each session header displays one compact toggle icon that smoothly slides open right-to-left inside the same row height to reveal **Share All**, **Copy All**, and **More** options (Rename, Add Note/Image, Move All, Vault All, Tag All, Mark All Solved/Unsolved, Select Items, Clear).
- **Multi-Select Bulk Actions & Undo:** Long-press any card to enter selection mode for bulk Move, Vault/Unvault, Tag, Solved, Share, or Delete, backed by a floating Undo bar with timer.
- **Clean `Copy All`:** Copies only plain numbered doubts—zero auto-prompt headers.

### 3. Subject Vault & Active Recall Revise Mode
- **Hierarchical Vault:** Organize permanent doubts & notes inside custom-colored **Subjects → Chapters** with animated progress rings, immune to auto-delete.
- **Active Recall (`ReviseActivity`):** 3D-tilt swipeable flashcards with zoomable screenshots, tap/hold-to-peek frosted answer curtain, `Got It!` / `Still Stuck` re-queueing, rounded progress bar, and completion summary with confetti.

### 4. Dedicated Settings Screen (`SettingsActivity`)
- Full-screen Material 3 minimal Settings with instant auto-save:
  - **Appearance:** Theme selector (`System`, `Light`, `Dark`).
  - **Session Preferences:** Auto session prompt toggle & default quick duration (`Ask`, `30 min`, `1 hr`).
  - **App Behaviour:** Clear prompt after Copy All & auto-delete (`Off`, `3 days`, `7 days`, Vault-safe).
  - **Data & Storage:** Export / Restore JSON v2 backup, live private storage stats, and orphan file cleanup.
  - **Device & Help:** Live battery optimization status pill & action, Gesture & Shortcut Guide, and app version info.

> *Note: Earlier experimental Gemini voice recording/transcription features were intentionally removed and are not part of the app.*

---

## Build & Release Infrastructure

> **Zero local Android SDK / Gradle builds:** All builds run exclusively on **GitHub Actions** (`.github/workflows/android-build.yml`).

- **Workflow:** `Android Debug Build` builds `app/build/outputs/apk/debug/app-debug.apk` on `ubuntu-latest` (JDK 17, Gradle 8.7), uploads artifact `doubt-bubble-debug-apk`, and publishes `DoubtBubble-debug.apk` to GitHub Release `v<versionName>`.
- **Permanent Signing:** `app/build.gradle.kts` signs both `debug` and `release` builds with `app/fixed-debug.keystore` (`signingConfigs.debug`) to guarantee seamless in-place updates without losing local data.

---

## Documentation

- [`AGENTS.md`](AGENTS.md) — Strict workflow rules, locked UI/UX contracts, and pre-edit checklist.
- [`PROJECT_CONTEXT.md`](PROJECT_CONTEXT.md) — Detailed architecture map, data schemas, and component reference.
