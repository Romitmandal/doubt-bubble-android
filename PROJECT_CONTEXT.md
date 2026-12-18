# PROJECT_CONTEXT.md — DoubtBubble Architecture & Technical Reference

Complete technical reference for **`Romitmandal/doubt-bubble-android`** verified against branch `main` (`versionName = "1.8"`, `versionCode = 9`).

---

## 1. Identity, Build & CI Infrastructure

| Property | Value | Source |
|---|---|---|
| App Name | `DoubtBubble` | `settings.gradle.kts`, `strings.xml` |
| `applicationId` / `namespace` | `com.romit.doubtbubble` | `app/build.gradle.kts` |
| Version | `versionCode = 9`, `versionName = "1.8"` | `app/build.gradle.kts` |
| SDK Levels | `minSdk = 26`, `compileSdk = 34`, `targetSdk = 34` | `app/build.gradle.kts` |
| Toolchain | AGP `8.5.2`, Kotlin `1.9.24`, Java/JVM `17`, Gradle `8.7` | `build.gradle.kts`, `gradle-wrapper.properties` |
| ViewBinding | Enabled (`buildFeatures { viewBinding = true }`) | `app/build.gradle.kts` |
| Dependencies | `core-ktx:1.13.1`, `appcompat:1.7.0`, `material:1.12.0`, `recyclerview:1.3.2`, `constraintlayout:2.1.4` | `app/build.gradle.kts` |
| Signing Keystore | `app/fixed-debug.keystore` (`alias: androiddebugkey`, `pass: android`) | `app/build.gradle.kts` |
| CI Workflow | `.github/workflows/android-build.yml` (`Android Debug Build`) | `.github/workflows/android-build.yml` |
| CI Output Artifact | `doubt-bubble-debug-apk` (`app/build/outputs/apk/debug/app-debug.apk`) | `.github/workflows/android-build.yml` |
| CI GitHub Release Asset | `DoubtBubble-debug.apk` under tag `v${versionName}` | `.github/workflows/android-build.yml` |

### Manifest Permissions & Components (`app/src/main/AndroidManifest.xml`)
- **Permissions:** `INTERNET`, `SYSTEM_ALERT_WINDOW`, `RECORD_AUDIO`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.
- **`<queries>`:** `android.speech.RecognitionService` (required on Android 11+ for `SpeechRecognizer`).
- **`MainActivity`:** `launchMode="singleTop"`, `exported="true"`.
- **`OverlayService`:** `exported="false"`, `foregroundServiceType="microphone|specialUse"`, `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`.

---

## 2. File-by-File Architecture Map

### Kotlin Sources (`app/src/main/java/com/romit/doubtbubble/`)

| File | Responsibility | Key Symbols |
|---|---|---|
| `model/DoubtItem.kt` | Immutable data model for a saved doubt (including optional time-session metadata). | `DoubtItem` |
| `data/DoubtRepository.kt` | Thread-safe singleton managing `filesDir/doubts.json`, atomic writes (`doubts.json.tmp`), safe legacy migration, day/session grouping, plain `Copy All`, text/JSON export, section clear, and age-based purge. | `DoubtRepository`, `DayGroup`, `SessionGroup`, `AddResult`, `formatSessionForCopy()`, `exportAllAsText()`, `exportAllAsJson()`, `purgeOldDoubts()` |
| `data/SessionPrefs.kt` | Singleton wrapping `doubt_bubble_session_prefs`: active locked session, 1-time prompt suppression, auto-delete/clear settings, legacy single-key migration, up to 5 Gemini API keys, independent per-slot cooldowns, voice mode, and live status summary. | `SessionPrefs`, `ActiveSession`, `KeyEntry`, `QuickDuration`, `AutoDeleteMode`, `VoiceMode`, `GeminiCooldownDuration`, `OpenPromptBehavior`, `MAX_GEMINI_KEYS = 5` |
| `data/GeminiTranscriber.kt` | Lightweight `HttpURLConnection` client executing `gemini-3.8-flash` audio transcription on a single-thread executor with sequential multi-key rotation, rotatable error detection (`429`/`403`/`401`/invalid-`400`), network cooldown handling, and guaranteed audio cleanup. | `GeminiTranscriber`, `RotationResult`, `transcribeWithRotation()` |
| `service/OverlayService.kt` | Foreground overlay service orchestrating all 5 `WindowManager` views (bubble, close target, mic target, Mini-Bar/Expanded card, circular dial overlay), IME/focus flags, draft persistence, Hold & Swipe-Up Red Mic `MediaRecorder` capture, and headless `SpeechRecognizer` fallback. | `OverlayService`, `ActiveVoiceEngine`, `HOLD_FOR_MIC_MS = 375L`, `MAX_LOCAL_SILENT_TIMEOUTS = 6` |
| `ui/MainActivity.kt` | Dashboard screen: sequential runtime permission onboarding (`SYSTEM_ALERT_WINDOW`, `RECORD_AUDIO`, `POST_NOTIFICATIONS`, battery optimization), startup auto-purge, active session strip, `DoubtAdapter` list, `Copy All` / `Clear` / `Edit` / `Export` / `Settings` handlers. | `MainActivity` |
| `ui/DoubtAdapter.kt` | `ListAdapter` + `DiffUtil` rendering 3 row types (`DayHeader`, collapsible `SessionHeader`, indented `DoubtRow`) with section collapse tracking (`collapsedSectionKeys`). | `DoubtAdapter`, `Row` (`DayHeader`, `SessionHeader`, `DoubtRow`) |
| `ui/CircularSessionDialView.kt` | Hardware-accelerated transparent custom `View` rendering the concentric Minute (outer orange ring), Hour (inner dark ring), and Center (`START`/`END` + Moon/Sun `AM`/`PM` pill) clock dial. | `CircularSessionDialView`, `Step` (`START`, `END`), `DragZone` |
| `ui/SessionDialDialog.kt` | Transparent `Dialog` wrapper hosting `overlay_session_dial.xml` for setting/editing sessions directly from `MainActivity` (including inline `+ Label` pill). | `SessionDialDialog` |
| `ui/SettingsDialog.kt` | Material alert dialog controller for up to 5 masked Gemini API keys (`+ Add API Key`, clear buttons), Voice Mode, Cooldown duration, `Reset All Keys Now`, live voice status line, session prompt toggles, clear-after-copy toggle, auto-delete options, Export, and Battery Check. | `SettingsDialog` |

### Layouts & Key Resources (`app/src/main/res/`)

| Resource | Responsibility |
|---|---|
| `layout/activity_main.xml` | Main app screen: header (`Export`, `Settings` gear), status card (Bubble toggle + active session strip), `rvDoubts`, and `layoutEmpty`. |
| `layout/overlay_bubble.xml` | Compact `44dp` floating bubble (`ivBubble` with `bg_bubble.xml` + `ic_bubble.xml`). |
| `layout/overlay_close_target.xml` | Bottom-center `60dp` drag-to-close `×` target (`ivCloseTarget`). |
| `layout/overlay_mic_target.xml` | Floating `50dp` red mic target (`ivMicTarget`) displayed `82dp` above the bubble on long-press. |
| `layout/overlay_card.xml` | Dual-mode capture container toggling between **Mini-Bar** (`layoutMiniDragHandle`, `etDoubt`, `layoutMiniActions`, optional `layoutQuickPrompt`) and **Expanded Card** (`layoutCardHeader`, `etTitle`, `etDoubt`, `layoutSessionStrip`, `layoutFullActions`). |
| `layout/overlay_session_dial.xml` | Transparent full-screen container centering `CircularSessionDialView` + glass `+ Label` pill (`bg_pill_glass.xml`) with inline `etDialLabel`. |
| `layout/item_day_header.xml` | Day header row (`Day N • Date`, total & resolved counts). |
| `layout/item_session_header.xml` | Collapsible session card (`⏱` or `📂`, title + doubt count, resolved/expand hint, chevron, `Copy All`, `Clear`). |
| `layout/item_doubt.xml` | Indented (`8dp` start margin) doubt card with title, optional subject badge, optional `Resolved` badge, content preview (max 4 lines), timestamp, and resolve/edit/delete buttons. |
| `layout/dialog_edit_doubt.xml` | Edit doubt dialog with title, multi-line content, 5 subject filter chips (`Math`, `Science`, `SST`, `English`, `Other`), and resolved switch. |
| `layout/dialog_settings.xml` | Scrollable settings dialog containing 5 Gemini key rows, Voice Mode, Cooldown, Reset button, session prompt & auto-delete radios, and Export/Battery buttons. |
| `values/themes.xml` | `Theme.DoubtBubble` (`DayNight.NoActionBar`) and `Theme.DoubtBubble.TransparentDialog` (`windowIsTranslucent`, `windowIsFloating = false`, `backgroundDimEnabled = false`). |
| `values/colors.xml` & `values-night/colors.xml` | Light/Dark Material palette plus dial orange (`#F97316`), dark surface (`#F2090D16`), and session strip colors. |
| `drawable/bg_bubble.xml` & `bg_bubble_recording.xml` | Subtle translucent dark ring (`#A60F172A`, `#88FFFFFF` stroke) vs solid red recording circle (`#DC2626`, `#FFFFFF` stroke). |

---

## 3. Data Schemas & `SharedPreferences` Reference

### `filesDir/doubts.json` (`DoubtItem` Array)

Written atomically via `filesDir/doubts.json.tmp` → `renameTo(storageFile)` (falls back to direct write if rename fails).

| JSON Field | Kotlin Type | Default / Migration Behavior | Notes |
|---|---|---|---|
| `id` | `String` | `UUID.randomUUID().toString()` | Unique primary key |
| `title` | `String` | Auto `"Doubt $nextNum"` on save if blank; `"Doubt"` on missing JSON | Per-day sequential numbering (`computeNextNumberForDateLocked`) |
| `content` | `String` | `""` | Trimmed doubt body or voice transcript |
| `subject` | `String` | `""` | Empty from overlay; editable in `MainActivity` (`Math`, `Science`, `SST`, `English`, `Other`) |
| `dateIso` | `String` | `LocalDate.now().toString()` (`YYYY-MM-DD`) | Used for Day grouping & auto-delete cutoff |
| `createdAtMillis` | `Long` | `System.currentTimeMillis()` | Epoch ms for sorting and `hh:mm a` display |
| `resolved` | `Boolean` | `false` | Strikethrough & badge in `DoubtAdapter` |
| `sessionId` | `String?` | `null` if missing/null/blank | Links doubt to a locked time session; `null` → `General / No Time Set` |
| `sessionLabel` | `String` | `""` (omitted from JSON if blank) | Max 20 chars via `SessionPrefs.sanitizeLabel()` |
| `sessionStartMillis` | `Long?` | `null` if missing/null/`<= 0L` | Session start epoch ms (omitted if `null`) |
| `sessionEndMillis` | `Long?` | `null` if missing/null/`<= 0L` | Session end epoch ms (omitted if `null`) |

### `SharedPreferences` — `doubt_bubble_session_prefs` (`SessionPrefs.kt`)

| Key | Type | Default | Purpose |
|---|---|---|---|
| `active_session_id` | `String?` | `null` | UUID of active locked session |
| `active_session_start` | `Long` | `0L` | Active session start epoch ms |
| `active_session_end` | `Long` | `0L` | Active session end epoch ms (auto-expires when `nowMillis > end`, setting suppression `false`) |
| `active_session_label` | `String` | `""` | Sanitized label (max 20 chars) |
| `suppressed_for_current_run` | `Boolean` | `false` | Set `true` when user taps `"Not this time"` (`suppressForCurrentRun()`) |
| `setting_ask_session_auto` | `Boolean` | `true` | Auto-prompt or auto-start session when opening floating Mini-Bar |
| `setting_quick_duration` | `String` | `"ask"` | `"ask"` (`ASK_EVERY_TIME`), `"30m"` (`THIRTY_MIN`), `"1h"` (`ONE_HOUR`) |
| `setting_ask_clear_after_copy` | `Boolean` | `false` | Show confirmation dialog to clear section after `Copy All` |
| `setting_auto_delete_days` | `Int` | `0` | `0` (`OFF`), `3` (`DAYS_3`), `7` (`DAYS_7`) |
| `setting_voice_mode` | `String` | `"gemini_auto"` | `"gemini_auto"`, `"always_local"`, `"always_gemini"` |
| `setting_gemini_cooldown_duration` | `String` | `"5h"` | `"manual"` (`-1L`), `"5h"` (`18_000_000L`), `"1h"` (`3_600_000L`) |
| `setting_gemini_api_key_0..4` | `String` | `""` | Up to 5 trimmed Gemini API keys (`slot` `0..4`); editing clears that slot's cooldown |
| `gemini_key_cooldown_active_0..4` | `Boolean` | `false` | Independent per-slot cooldown flag |
| `gemini_key_cooldown_until_0..4` | `Long` | `0L` | Epoch ms when cooldown expires (`0L` for `MANUAL_ONLY`) |
| `gemini_key_cooldown_reason_0..4` | `String?` | `null` | Reason string (e.g., `"limit hit"`, `"auth 403"`, `"network error"`) |
| `setting_gemini_api_key` *(legacy)* | `String` | — | Migrated into `setting_gemini_api_key_0` on `SessionPrefs` init and removed |

### `SharedPreferences` — `doubt_bubble_draft` (`OverlayService.kt`)

| Key | Type | Purpose |
|---|---|---|
| `draft_title` | `String` | Persists `etTitle` text on edit; cleared on `Cancel`, `X`, `Clear`, or `Save` (preserved on `_` Minimize) |
| `draft_content` | `String` | Persists `etDoubt` text on edit; cleared on `Cancel`, `X`, `Clear`, or `Save` (preserved on `_` Minimize) |

---

## 4. Core User & Technical Workflows

### A. Floating Overlay & IME Synchronization (`OverlayService.kt`)
1. **Bubble → Mini-Bar (`showCard()`):** Removes bubble, evaluates `sessionPrefs.resolvePromptOnFloatingOpen()`, peeks next daily doubt number, resets state (`isMiniBarMode = true`, `isExpanded = false`, `userDraggedMiniBar = false`), clears `FLAG_NOT_FOCUSABLE`, sets `SOFT_INPUT_ADJUST_RESIZE`, attaches `cardBinding.root`, and focuses `etDoubt` via `ViewTreeObserver.OnWindowFocusChangeListener` once window focus arrives.
2. **IME Positioning:** `WindowInsetsCompat.Type.ime()` measures keyboard height (`imeBottom`) and computes `lastKnownImeTopCardY`, keeping Mini-Bar `6dp` above the keyboard (unless manually dragged) and shifting Expanded Card up if overlapping. Hiding IME via Back resets `setKeyboardMode(showKeyboard = false)` (restoring `FLAG_NOT_FOCUSABLE`) while keeping the card open for dragging/tapping.
3. **Mini-Bar ↔ Expanded Card:** `btnMiniExpand` switches to Expanded Card (`width = min(90% screenW, 420dp)`), revealing `layoutCardHeader`, `etTitle`, `layoutSessionStrip`, and `layoutFullActions`. `btnMiniBar` returns to Mini-Bar and focuses `etDoubt`.
4. **Collapse (`collapseToBubble(clearDraft)`):** Clears focus, hides IME, restores `FLAG_NOT_FOCUSABLE`, resets `isMiniBarMode = true` & `isExpanded = false`, optionally clears `doubt_bubble_draft`, removes card, and re-adds bubble.

### B. Hold & Swipe-Up Voice Capture & 5-Key Rotation
1. **Gesture (`setupBubbleTouch()`):**
   - `ACTION_DOWN` schedules `longPressRunnable` (`375 ms`). Dragging beyond `touchSlop` before 375 ms cancels arming and enters standard bubble move + bottom close target (`68dp` hit radius).
   - After 375 ms stationary, `isMicGestureArmed = true`, haptic `LONG_PRESS` fires, and `micTargetBinding` appears `82dp` above the bubble.
   - Moving up within `58dp` of `ivMicTarget` (or `dy <= -48dp && abs(dx) <= 76dp`) arms `overMicTarget = true` (`1.22f` highlight + `VIRTUAL_KEY` haptic). Moving down `dy > 48dp` cancels mic arming and shows the bottom close target.
   - Releasing while `overMicTarget == true` snaps the bubble to the nearest edge and calls `startRedBubbleVoiceCapture()`.
2. **Engine Routing (`startRedBubbleVoiceCapture()`):**
   - Checks `RECORD_AUDIO` and re-runs `startForegroundCompat()` if the service was originally started without mic FGS type.
   - `ALWAYS_LOCAL` → `startLocalSpeechRecording()`.
   - `GEMINI_AUTO_FALLBACK` → uses `startGeminiAudioRecording()` if `getAvailableKeys()` is non-empty; otherwise starts `SpeechRecognizer` (toasts if zero keys configured, silently falls back if all keys are in cooldown).
   - `ALWAYS_GEMINI` → requires at least one non-cooled-down key (shows guidance toast otherwise).
3. **Gemini Recording & Multi-Key Rotation (`GeminiTranscriber.kt`):**
   - `MediaRecorder` records `MPEG_4` / `AAC` (`16000 Hz`, `32000 bps`) to `cacheDir/doubt_audio.m4a`. Recordings `< 512 bytes` are deleted with `"Recording too short"`.
   - `GeminiTranscriber.transcribeWithRotation()` encodes the file once to Base64 (`NO_WRAP`) and posts to `https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent` (`x-goog-api-key` header, `temperature: 0.1`, `15s` connect / `30s` read timeout).
   - On `429`, `403`, `401`, or `400` matching `API_KEY_INVALID` / `API key not valid`: invokes `onKeyCooldown(slotIndex, reason)`, toasts `"Key X limit hit → Using Key Y"`, and retries the same Base64 payload with the next key.
   - On `IOException`: puts remaining keys in cooldown (`"network error"`) and returns `NetworkFailure`.
   - `finally` always deletes `cacheDir/doubt_audio.m4a`.
   - On `Success`, `OverlayService` saves via `repository.addDoubt(rawTitle = "", content = result.text, subject = "", session = activeSession)` and toasts `"Doubt saved ✓"`.
4. **Headless Local Mic (`SpeechRecognizer`):**
   - Runs `ACTION_RECOGNIZE_SPEECH` (`LANGUAGE_MODEL_FREE_FORM`, partial results enabled, `2500L` silence length) with no UI dialog, restarting automatically between utterances (`150ms`) until tapped again or `6` consecutive silent timeouts (`MAX_LOCAL_SILENT_TIMEOUTS`).

### C. Concentric Circular Session Dial (`CircularSessionDialView.kt`)
- **Zones:**
  - `dist <= centerR`: `AM_PM` pill if within `amPmHitR` (`0.34 * centerR`) of `amPmCenterY` (`cy + 0.54 * centerR`), else `CENTER`.
  - `centerR < dist <= 0.745 * maxR`: `HOUR` (`1–12` via `30°` steps).
  - `0.745 * maxR < dist <= 1.07 * maxR`: `MINUTE` (`0–59` via `6°` steps).
  - `> 1.07 * maxR`: `OUTSIDE` (tap cancels).
- **Two-Step Flow:** Starts on `Step.START` (auto-syncing `END = START + 1h` until `END` is manually edited). First `CENTER` tap switches to `Step.END`; second `CENTER` tap resolves timestamps (if `endLocal <= startLocal`, rolls `endDate` to `today.plusDays(1)`), triggers `VIRTUAL_KEY` haptic, and locks `ActiveSession`.

### D. Grouping, Clean `Copy All` & Cleanup (`DoubtRepository.kt`, `MainActivity.kt`)
- **Grouping:** Dates are sorted ascending to assign `Day 1`, `Day 2`, ..., then reversed so the newest day appears at the top. Within each day, doubts group by `sessionId` (timed sections first sorted descending by `sortTimestamp`, followed by `General / No Time Set`).
- **`Copy All`:** Calls `DoubtRepository.formatSessionForCopy(session)` → `formatDoubtListPlain(session.doubts)` (plain numbered doubts `[Subject] Title (Resolved)\nContent` with zero extra headers). If `askToClearAfterCopyAll` is enabled, prompts to delete that section's doubts after copying.
- **Export:** `Export` button / Settings Export offers `Share All as Plain Text` (`exportAllAsText()`), `Share All as JSON Backup` (`exportAllAsJson()`), and `Copy All to Clipboard`.
- **Auto-Delete:** `MainActivity.onCreate()` and `SettingsDialog` changes run `repository.purgeOldDoubts(days)` when `autoDeleteMode` is `3` or `7` days.
