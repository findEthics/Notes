# Back-nav flicker fix + checklist Enter spacing

## Overview
Two small Notes app fixes:
1. Returning from a note to the list shows a momentary thin grey horizontal line at the top. Cause (strongest candidate): list's `LinearProgressIndicator` flashes because every `ON_RESUME`/data-change reload sets `loading = true`.
2. Enter on a checkbox line should leave a blank line before the new checkbox, for readability.

## Business & UX Decisions
- Flicker: progress indicator only on the very first load (before any load has completed). Later reloads (resume, back nav, data-change listener) refresh silently — existing rows stay visible anyway, so the bar adds no info, only flicker. Nav transitions untouched.
- Enter on nonempty checkbox line → `"\n\n☐ "` (one blank line, then new unchecked box, caret after `"☐ "`). Always, even if a blank line already exists below. Applies to mid-line split too (text after caret moves to the new box line as today).
- Unchanged: Enter on empty checkbox line (removes marker, no newline), Shift+Enter (plain newline), Ctrl+I/Ctrl+O (still insert `"\n☐ "` directly below — user chose Enter only).

## Technical Decisions
### 1. Loading indicator (`MainActivity.kt`)
- Current: `load()` (~L488–497) sets `loading = true`, reads DB on executor, then `runOnUiThread { loading = false; notes = n; tasks = t }`. List item at ~L326–327: `if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth().testTag("loading")) }`.
- Change: add a `hasLoaded` state (e.g. `var hasLoaded by mutableStateOf(false)`), set `true` in the UI-thread completion (success and error paths, wherever `loading = false` is set). Render indicator only `if (loading && !hasLoaded)`. Use a flag, not "lists empty", so an empty DB doesn't flash on every resume.
- Keep `loading` semantics otherwise (don't remove reloads; don't touch error handling / `ErrorNotice`).
- If the read-only list rendered under predictive back (~L137) uses the same item code, it gets the fix for free; don't restructure it.

### 2. Checklist Enter (`NoteEditor.kt` `noteChecklistEnter`, ~L86–95)
Change only the nonempty branch:
```kotlin
else value.copy(text = value.text.replaceRange(caret, caret, "\n\n☐ "), selection = TextRange(caret + 4))
```
Hardware Enter (`NoteScreen.kt:253`) and IME newline (`NoteInputTransformation`, `NoteEditor.kt:145–162`) both call this fn — verify IME path computes caret from the returned selection rather than assuming +3.

## Relevant Files
- `app/src/main/java/com/example/notes/MainActivity.kt` — `load()`, list items, ON_RESUME reload.
- `app/src/main/java/com/example/notes/NoteEditor.kt` — `noteChecklistEnter`, `insertNextLineCheckbox` (don't change), `NoteInputTransformation`.
- `app/src/main/java/com/example/notes/NoteScreen.kt` — Enter dispatch (read only).
- `app/src/test/java/com/example/notes/NoteEditorTest.kt` — L57–94 checklist Enter tests.
- `app/src/androidTest/...` — grep for `"loading"` test tag / checklist Enter expectations (`"\n☐ "`) and update if affected.

## Acceptance Criteria
- Progress indicator renders only while first load is in progress; after any completed load, subsequent reloads never show it.
- `noteChecklistEnter` on `"☐ buy milk|"` → `"☐ buy milk\n\n☐ |"`; on `"☑ done|"` → `"☑ done\n\n☐ |"`; mid-line `"☐ buy| milk"` → `"☐ buy\n\n☐ | milk"` (caret marked `|`).
- Empty box Enter, Shift+Enter, selection-non-collapsed behavior, Ctrl+I/Ctrl+O output unchanged.
- IME Enter produces the same result as hardware Enter.
- Unit tests updated and passing; build + lint pass.

## Tests to Add/Run
- Update `NoteEditorTest` continuation/mid-line/checked→unchecked expectations to `"\n\n☐ "` and caret +4; keep empty-marker / Shift / selection / next-line-checkbox tests as is.
- Update any instrumented test asserting old `"\n☐ "` Enter output or the `loading` tag on reload (grep; don't run emulator tests unless updated — if updated, run `ANDROID_SERIAL=emulator-5560 ./gradlew :app:connectedDebugAndroidTest`).
- Run: `./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest` (JDK 21, `ANDROID_HOME=/Users/susuresh/Library/Android/sdk`).
- Install debug APK update-only on emulator-5558: `adb -s emulator-5558 install -r app/build/outputs/apk/debug/app-debug.apk` (never uninstall/wipe). User does visual check.

## Scope Guardrails
- Don't touch nav transitions, predictive back logic, insets, themes, DB, or reload triggers.
- Don't change `insertNextLineCheckbox` or empty-box termination.
- No commits.

## Open Questions & Risks
- Flicker cause is the strongest code-level candidate, not visually confirmed. If the user still sees the line, next suspects: fade transition exposing window background, or list `HorizontalDivider` row separators during slide.

## Implementation Task List
- [ ] Add `hasLoaded` flag in MainActivity; gate `LinearProgressIndicator` on `loading && !hasLoaded`.
- [ ] Change `noteChecklistEnter` nonempty branch to `"\n\n☐ "`, caret +4; check IME transformation path.
- [ ] Update `NoteEditorTest`; grep androidTest for affected expectations.
- [ ] Run build/lint/unit tests; report pass/fail.
- [ ] Install debug APK update-only on emulator-5558.
