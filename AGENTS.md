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
   - Current state: `applicationId = "com.romit.doubtbubble"`, `versionCode = 9`, `versionName = "1.8"`, `compileSdk = 34`, `minSdk = 26`, `targetSdk = 34`.
   - Bump `versionCode` (+1) and `versionName` only when shipping app code/resource changes—never on docs-only commits.
5. **Dependencies & Tooling Restraint:**
   - Kotlin `1.9.24`, AGP `8.5.2`, ViewBinding enabled (`buildFeatures { viewBinding = true }`).
   - Only standard AndroidX + Material (`core-ktx`, `appcompat`, `material`, `recyclerview`, `constraintlayout`). Keep network/JSON/audio logic lightweight (`HttpURLConnection`, `org.json`, `MediaRecorder`, `SpeechRecognizer`) without adding heavy SDK dependencies unless requested.

---

## 2. Locked Design & Behavior Contracts (Do Not Regress)

1. **Minimal Floating Bubble (`overlay_bubble.xml`, `bg_bubble.xml`):**
   - `44dp` icon inside `4dp` padding (`ImageView` `ivBubble`) with translucent dark circle (`#A60F172A`) and subtle `1.25dp` `#88FFFFFF` stroke.
   - **NEVER** restore a thick solid blue circle blob.
   - Keep smooth edge-snap (`snapBubbleToEdge()`, `200L` `ValueAnimator`) and bottom-center drag-to-close `×` target (`overlay_close_target.xml`, `68dp` hit radius).
2. **Default Mini-Bar & Collapse State Reset (`OverlayService.kt`, `overlay_card.xml`):**
   - Single bubble tap (`showCard()`) **MUST** open **Mini-Bar mode** (`isMiniBarMode = true`, `isExpanded = false`, `userDraggedMiniBar = false`) anchored above the keyboard with `etDoubt` focused and IME shown.
   - Expanded Card opens **only** when tapping `btnMiniExpand` (`⤢`).
   - `collapseToBubble(clearDraft)` (used by `_` `btnMinimize`, `Cancel`, `X` `btnMiniClose`, and post-save) **MUST**:
     - clear focus and hide IME (`imm.hideSoftInputFromWindow`)
     - restore `WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE` (`applyKeyboardFlags(false)`)
     - reset `isMiniBarMode = true`, `isExpanded = false`, `userDraggedMiniBar = false`, `wasImeVisible = false`, `lastKnownImeTopCardY = null`, `preKeyboardCardY = null`
     - remove the card and re-attach the bubble (`showBubble()`).
3. **Streamlined Expanded Card (`overlay_card.xml`):**
   - **NO** side `Mic` / `Keyboard` buttons and **NO** subject chips inside the overlay card (subject tagging belongs only in `MainActivity.showEditDialog` via `dialog_edit_doubt.xml`).
   - Keep the **Session Time Strip** (`layoutSessionStrip` with `btnSessionReset` `Reset` and `btnSessionEdit` `+ Set Time` / `Edit`).
4. **Transparent Concentric Circular Time-Session Dial (`CircularSessionDialView.kt`, `overlay_session_dial.xml`, `SessionDialDialog.kt`):**
   - **NO rectangular popup box or dim background:** `dialRoot` / `dialContent` stay transparent, `FLAG_DIM_BEHIND` is cleared, and gaps between rings remain see-through.
   - Diameter = `0.78f * min(widthPixels, heightPixels)` (min `220dp`).
   - **Inner dark ring (`hourRingR = 0.585 * maxR`):** Hour `1–12`.
   - **Outer orange ring (`outerR = 0.875 * maxR`):** Minute `0–59`.
   - **Bottom center pill:** `AM` (Sun) / `PM` (Moon).
   - **Gestures:** 1st center tap = `START → END`; 2nd center tap = Confirm & Lock (rolls end date +1 day if `end <= start` local time); outside tap or Back key = Cancel.
5. **Main App Grouping, Clean `Copy All` & Data Safety (`DoubtRepository.kt`, `DoubtAdapter.kt`, `MainActivity.kt`, `SessionPrefs.kt`):**
   - Group by Day (`Day N • EEE, MMM d, yyyy`, newest day first, numbered chronologically from earliest day) → collapsible Time-Session cards (timed sessions sorted above `General / No Time Set`).
   - **HARD RULE — NO Auto-Prompt Header in `Copy All`:** `DoubtRepository.formatSessionForCopy(session)` MUST return `formatDoubtListPlain(session.doubts)` only—plain numbered doubts, no AI prompt headers, no section/date headers.
   - **Safe `doubts.json` Migration:** `DoubtRepository.loadFromDisk()` must gracefully load legacy items missing `sessionId`, `sessionLabel`, `sessionStartMillis`, or `sessionEndMillis` as `null` / `""` (`General / No Time Set`), and write atomically via `doubts.json.tmp`.
   - **1-Time Non-Nagging Session Prompt:** Tapping `"Not this time"` (`btnQuickSkip`) sets `suppressed_for_current_run = true` (`SessionPrefs.suppressForCurrentRun()`); never re-show the prompt until a session is started/reset or expires (`nowMillis > end`).
6. **Hold & Swipe-Up Red Mic & Multi-Key Rotation (`OverlayService.kt`, `GeminiTranscriber.kt`, `SessionPrefs.kt`, `SettingsDialog.kt`):**
   - Hold bubble (`HOLD_FOR_MIC_MS = 375L`) & swipe UP (`micTargetBinding` `82dp` above bubble) arms and triggers Red Mic recording (`bg_bubble_recording` + pulsing `ic_mic`). **Never** open a keyboard or Google Web Speech UI popup.
   - Active Gemini endpoint in `GeminiTranscriber.kt`:
     `https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent`
   - Sequential rotation across up to `5` keys (`SessionPrefs.MAX_GEMINI_KEYS = 5`, `Key 1 → ... → Key 5 → Local Mic fallback`), skipping cooled-down keys.
   - Rotatable errors (`429`, `403`, `401`, and `400` with `API_KEY_INVALID` / `API key not valid`) place the failing slot in cooldown (`activateKeyCooldown`) and immediately retry the **same** `cacheDir/doubt_audio.m4a` audio payload with the next key.
   - **Always** delete `cacheDir/doubt_audio.m4a` in `finally` / stop / cancel paths.
   - Preserve `VoiceMode` (`GEMINI_AUTO_FALLBACK`, `ALWAYS_LOCAL`, `ALWAYS_GEMINI`), `GeminiCooldownDuration` (`MANUAL_ONLY`, `FIVE_HOURS`, `ONE_HOUR`), `Reset All Keys Now` (`btnResetGeminiNow`), and headless `SpeechRecognizer` fallback (`MAX_LOCAL_SILENT_TIMEOUTS = 6`).

---

## 3. For Future AI Chats — Pre-Edit Checklist

Before editing or committing any change:
- [ ] Did I inspect the target file(s) on `main` rather than relying on memory?
- [ ] Am I avoiding ALL local Gradle / SDK / emulator executions?
- [ ] Does my change preserve `app/fixed-debug.keystore` and `.github/workflows/android-build.yml`?
- [ ] If touching `OverlayService.kt`, does single tap still open Mini-Bar focused on `etDoubt`, does collapse restore `FLAG_NOT_FOCUSABLE` + `isMiniBarMode = true` + `isExpanded = false`, and does Hold & Swipe-Up keep zero keyboard/Web Speech popups?
- [ ] If touching `GeminiTranscriber.kt` / `SessionPrefs.kt`, are all 5 key slots, independent cooldowns, `gemini-3.8-flash`, same-audio retry (`429`/`403`/`401`/invalid-`400`), `doubt_audio.m4a` deletion, and Local Mic fallback intact?
- [ ] If touching `DoubtRepository.kt`, does `Copy All` (`formatSessionForCopy`) still output plain doubts with ZERO auto-prompt headers, and is `doubts.json` backward-compatible?
- [ ] Did I bump `versionCode` & `versionName` in `app/build.gradle.kts` if shipping code changes (or add `[skip ci]` if docs-only)?
