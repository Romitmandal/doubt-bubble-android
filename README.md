# DoubtBubble (`com.romit.doubtbubble`)

Lightweight, offline-first Android app (Kotlin) for capturing MCQ doubts over quiz websites and study apps via a 3-state floating overlay, Hold & Swipe-Up voice dictation, and a concentric time-session dial.

- **Current Version:** `1.8` (`versionCode = 9`)
- **Min / Target SDK:** Android 8.0 (`minSdk = 26`) → Android 14 (`targetSdk = 34`)
- **Storage:** 100% local (`doubts.json` + `SharedPreferences`), zero analytics or forced backend

---

## Core Features

### 1. Minimal Floating Overlay (3 States)
- **Floating Bubble:** Compact `44dp` translucent circle (`bg_bubble.xml`) that smoothly snaps to the nearest screen edge and can be dragged to the bottom `×` target to stop the service.
- **Mini-Bar (Default on Tap):** Single-tapping the bubble opens a slim bar anchored directly above the keyboard with the doubt input immediately focused (`etDoubt`) for instant typing or saving.
- **Expanded Card (`⤢`):** Adds an optional title input (`Title (optional, auto Doubt #N)`), the **Session Time Strip**, and `Cancel` / `Clear` / `Save` controls. Drafts persist across minimize/reopen until saved or cleared.

### 2. Hold & Swipe-Up Red Mic Dictation (Multi-Key Gemini + Local Fallback)
- **Gesture:** Hold the floating bubble (~375 ms) and swipe **up** onto the red mic target (`↑`) to start hands-free voice capture—**without** opening the keyboard or Google's Web Speech popup.
- **Red Recording State:** The bubble turns pulsing red with a mic icon; tap the pulsing red bubble again to finish and auto-save the transcribed doubt into the active session.
- **5-Key Gemini Rotation:** Supports up to **5 Gemini API keys** (`gemini-3.8-flash` via `HttpURLConnection`), rotating sequentially (`Key 1 → Key 2 → ... → Key 5`) on `429` / `403` / `401` / invalid-key `400` errors while retrying the exact same recorded audio (`cacheDir/doubt_audio.m4a`) before deleting the temporary file.
- **Independent Cooldowns & Offline Fallback:** Each key slot tracks its own cooldown (`Manual Only`, `After 5 Hours` default, or `After 1 Hour`), with a **Reset All Keys Now** button in Settings and automatic fallback to headless on-device `SpeechRecognizer` in **Gemini AI (Auto-Fallback)** mode.

### 3. Concentric Circular Time-Session Dial
- Transparent floating clock overlay (~78% screen width, no rectangular dialog box) for grouping doubts into study/test sessions:
  - **Inner dark ring:** Hour (`1–12`)
  - **Outer orange ring:** Minute (`0–59`)
  - **Bottom center pill:** `AM` (Sun) / `PM` (Moon)
  - **Center taps:** 1st tap advances `START → END`; 2nd tap confirms & locks the session; tapping outside or pressing Back cancels.
  - **Optional `+ Label` pill:** Attach up to a 20-character session label (e.g., `Geo`, `Mock 4`).

### 4. Main App Organization, Clean Copy & Settings
- **Day & Collapsible Session Cards:** Doubts are organized by Day (`Day 1`, `Day 2`, ...) and collapsible Time-Session cards (`⏱ 06:00 PM – 07:00 PM • Label`, plus `📂 General / No Time Set` for untimed doubts).
- **Clean `Copy All`:** Copies **only** the plain numbered doubts in that section—never any auto-prompt header or extra wrapper text.
- **Per-Section & App Controls:** Clear individual sections, mark doubts resolved, edit title/content/subject tags (`Math`, `Science`, `SST`, `English`, `Other`), export all doubts as plain text or JSON backup, toggle 1-time non-nagging session prompts, enable "Ask to clear after Copy All", and configure auto-deletion (`Off`, `3 days`, `7 days`).

---

## Quick Usage

1. Open **DoubtBubble** and switch on **Floating Doubt Bubble**.
2. Grant **Display over other apps**, **Microphone**, **Notifications** (Android 13+), and optionally disable battery optimization (recommended for Vivo/OEM devices).
3. *(Optional)* Tap the **Settings (`⚙`)** icon to add up to 5 Gemini API keys and customize voice mode, cooldowns, session prompts, and auto-cleanup.
4. Switch to any browser or quiz app:
   - **Tap bubble:** Opens Mini-Bar above the keyboard.
   - **Hold ~375 ms + swipe up:** Starts Red Mic voice recording; tap red bubble to save.
   - **Drag bubble to bottom `×`:** Stops the overlay service.

---

## Build & Release Infrastructure

> **Zero local Android SDK / Gradle builds:** All builds run exclusively on **GitHub Actions** (`.github/workflows/android-build.yml`).

- **Workflow:** `Android Debug Build` (`.github/workflows/android-build.yml`) builds `app/build/outputs/apk/debug/app-debug.apk` on `ubuntu-latest` (JDK 17, Gradle 8.7), uploads artifact `doubt-bubble-debug-apk`, and publishes `DoubtBubble-debug.apk` to GitHub Release `v<versionName>`.
- **Permanent Signing:** `app/build.gradle.kts` signs both `debug` and `release` builds with the committed `app/fixed-debug.keystore` (`signingConfigs.debug`), preventing `"App not installed as package conflicts with an existing package"` errors across CI runs without requiring GitHub Secrets and preserving local `doubts.json` data across updates.

---

## Documentation

- [`AGENTS.md`](AGENTS.md) — Strict rules, locked UI/UX contracts, and technical handoff checklist for AI coding agents.
- [`PROJECT_CONTEXT.md`](PROJECT_CONTEXT.md) — Full file-by-file architecture map, `doubts.json` & `SharedPreferences` schemas, and detailed user/technical workflows.
