# Cloud sync for Notes (Vercel + Neon) with web editor

## Overview
User wanted cloud backup of the Notes SQLite DB, then expanded it: notes and to-dos must also be viewable and editable from a web page. So we build **two-way sync** instead of a file backup:
- A new Vercel project (`/Users/susuresh/genie/notes/notes-backup-server`) with a Neon Postgres DB, one sync API endpoint, and a static web page for CRUD.
- The Android app gets sync metadata (schema v3), a sync engine, WorkManager jobs, and a "Cloud sync" settings dialog.

Keep it simple: one table, one endpoint, last-write-wins, no frameworks.

## Business & UX Decisions
- **Sync, not file backup.** Web editing needs record-level data on the server. The server copy acts as the cloud backup. No whole-`.db` upload/restore (user chose "sync only" to cut code).
- **Last-write-wins per record.** One user, low conflict risk. If phone and web edit the same note between syncs, the newer `updated_ms` wins and the other edit is silently lost. User accepted this.
- **Sync triggers:** hourly background job (needs network) + "Sync now" button + auto sync when the app comes to the foreground + after leaving an editor (Done/Back). This way web edits show up on the phone quickly.
- **Existing local data is wiped on upgrade.** User confirmed nothing on current devices needs keeping (including emulator-5558). DB goes to v3; upgrading from v1/v2 drops and recreates the tables. This **knowingly overrides** the AGENTS.md "never drop/rebuild notes" rule, and AGENTS.md will be updated.
- **Auth = one shared token, entered in the UI.** The app dialog stores the server URL + token. The web page asks for the token once and keeps it in `localStorage`. The server checks `Authorization: Bearer <SYNC_TOKEN>`.
- **Settings UI:** a "Cloud sync" entry in the existing `FontSettingsDialog` (it already has a "Keyboard shortcuts" action). It opens a dialog with: server URL field, token field (password-masked), "Hourly sync" switch, "Sync now" button, and a status line (last success time / last error).
- **Web page:** a single vanilla HTML/JS page with no build step. It has Notes and To-dos tabs: list, open/edit a note in a textarea (first line = title, rest = content, same split as the app), create/delete notes, and add/edit/toggle/delete to-dos. Saving is an explicit button click. Plain styling is fine.
- **Deployment:** the implementer **attempts** the deploy itself with `npx vercel` (the CLI isn't installed globally, and no token exists in overcast-dev). The user may need to finish browser login and Neon Marketplace setup. If blocked, stop and write exact remaining steps in the server README.

## Technical Decisions

### Server (`/Users/susuresh/genie/notes/notes-backup-server`, own `git init`, not inside the Notes repo)
- Plain Vercel Node functions (`api/*.ts` or `.js`), like overcast-dev's `api/` pattern. No Next.js, no Vite. Static page at `public/index.html` (+ `public/app.js`).
- Deps: `@neondatabase/serverless` only (plus `typescript`/`@vercel/node` types if TS). Env vars: `DATABASE_URL` (auto-added by the Neon Marketplace integration) and `SYNC_TOKEN`.
- Schema (create with a `schema.sql` file and also `CREATE TABLE IF NOT EXISTS` lazily in the handler, so there's no migration tool):
```sql
CREATE SEQUENCE IF NOT EXISTS items_seq;
CREATE TABLE IF NOT EXISTS items (
  id uuid PRIMARY KEY,
  kind text NOT NULL CHECK (kind IN ('note','task')),
  title text NOT NULL DEFAULT '',
  content text NOT NULL DEFAULT '',
  text text NOT NULL DEFAULT '',
  completed boolean NOT NULL DEFAULT false,
  updated_ms bigint NOT NULL,
  deleted boolean NOT NULL DEFAULT false,
  seq bigint NOT NULL DEFAULT nextval('items_seq')
);
CREATE INDEX IF NOT EXISTS items_seq_idx ON items(seq);
```
- **Single endpoint `POST /api/sync`**
  - Request: `{ "cursor": <number, 0 = everything>, "changes": [ { id, kind, title, content, text, completed, updated_ms, deleted } ] }`
  - For each change, run an LWW upsert:
    ```sql
    INSERT INTO items (id,kind,title,content,text,completed,updated_ms,deleted)
    VALUES (...)
    ON CONFLICT (id) DO UPDATE SET kind=EXCLUDED.kind, title=EXCLUDED.title, content=EXCLUDED.content,
      text=EXCLUDED.text, completed=EXCLUDED.completed, updated_ms=EXCLUDED.updated_ms,
      deleted=EXCLUDED.deleted, seq=nextval('items_seq')
    WHERE items.updated_ms < EXCLUDED.updated_ms;
    ```
  - Response: `{ "cursor": <max seq returned or the input cursor>, "items": [rows with seq > request.cursor, ordered by seq] }`. Include deleted rows (tombstones) so clients can delete locally. The client's own just-pushed rows come back too. That's fine, because the client applies LWW.
  - Auth: missing or wrong bearer → 401. Compare with `crypto.timingSafeEqual` on equal-length buffers. Validate input shape at this trust boundary: kind enum, uuid format, `updated_ms` is a finite integer, strings under ~1 MB, at most 500 changes per request. Bad input → 400.
  - Handle method/CORS: only POST, and the page is same-origin so CORS isn't needed. Return JSON.
- **Web page** uses the same endpoint. Load = `POST {cursor:0, changes:[]}`, then filter out `deleted`. Edits push one change with `updated_ms: Date.now()` and a `crypto.randomUUID()` id for new items. Delete = change with `deleted:true`. Sort to-dos incomplete-first, like the app. Don't render note text as HTML (use `textContent`) to avoid XSS.
- Generate `SYNC_TOKEN` (e.g. `openssl rand -hex 32`). Save it to `/Users/susuresh/genie/notes/notes-backup-server/.sync-token` with mode `0600` and **gitignore it**. Never print it in logs or the final report. Set it with `npx vercel env add SYNC_TOKEN production` reading from that file via stdin.
- README: setup, deploy, the env vars, how to get the token (`cat .sync-token`), and the API contract.

### Android app
- **Schema v3** (`DatabaseHelper`, `EInkNotes.db`):
  - `notes`: keep the existing `id, title, content, timestamp` and add `sync_id TEXT NOT NULL UNIQUE`, `updated_ms INTEGER NOT NULL`, `dirty INTEGER NOT NULL DEFAULT 1`.
  - `tasks`: keep the existing columns/constraints and add the same three.
  - New `sync_tombstones(sync_id TEXT PRIMARY KEY, kind TEXT NOT NULL, deleted_ms INTEGER NOT NULL)`.
  - `onCreate` creates v3. `onUpgrade(old < 3 → 3)`: drop `notes`, `tasks`, and any legacy `subtasks`/`sync_tombstones` tables, then call `onCreate`. Keep throwing for unsupported paths (e.g. a downgrade, or `newVersion` ≠ 3).
  - Every insert sets `sync_id = UUID.randomUUID()`, `updated_ms = System.currentTimeMillis()`, `dirty = 1`. Every update/append/complete also bumps `updated_ms` and `dirty = 1`. Keep the existing display `timestamp`/`updated_at` logic unchanged; the UI keeps using it for sort and display.
  - Every delete (`deleteNotes`, `deleteTask(s)`) inserts a tombstone (`INSERT OR REPLACE`) in the same transaction.
  - New sync helpers, all in `DatabaseHelper`: `dirtyRows()`, `tombstones()`, `markClean(syncId, sentUpdatedMs)` (`UPDATE … SET dirty=0 WHERE sync_id=? AND updated_ms=?`, so edits made during a sync stay dirty), `clearTombstone(syncId, deletedMs)`, and `applyRemote(item)`:
    - If a local row has the same `sync_id`: apply only if `remote.updated_ms > local.updated_ms`. Deleted → delete the row without a tombstone. Otherwise update fields, set `updated_ms` = remote, `dirty = 0`, and display timestamp = remote ms formatted `yyyy-MM-dd HH:mm:ss.SSS` in local time (matching the existing format).
    - If there's no local row: skip if a local tombstone with `deleted_ms >= remote.updated_ms` exists, or if the remote row is deleted. Otherwise insert with `dirty = 0`.
  - Apply the whole pull batch in one transaction.
- **Blank rows:** the app inserts an empty note before opening the editor. `dirtyRows()` must exclude notes whose title and content are both blank, so they're never pushed.
- **SyncEngine** (`sync/SyncEngine.kt`): reads URL/token from prefs. Returns early (status "Not configured") if either is missing. Holds a process-wide lock (`synchronized` object or `Mutex`) so runs never overlap.
  1. Collect dirty rows + tombstones.
  2. POST `{cursor, changes}` with `HttpURLConnection` + `org.json` (both in the platform; **no new HTTP library**), 30s timeouts.
  3. On 2xx: `markClean`/`clearTombstone` the sent changes, `applyRemote` the returned items, and save the new cursor.
  4. Fire the existing data-change listener mechanism on the main thread so lists reload (`MainActivity.kt` ~L87 / `load()` ~L489).
  5. Record status (`last_success_ms` or `last_error`) in prefs.
  - Send in chunks of ≤500 changes. Loop the pull until no more items come back if needed; one round is fine when the item count is under the limit.
- **Prefs:** `SharedPreferences("cloud_sync")` keys: `url`, `token`, `hourly` (bool), `cursor` (long), `last_success_ms`, `last_error`. Exclude `cloud_sync.xml` from Android backup in both `res/xml/backup_rules.xml` and `data_extraction_rules.xml`. Changing URL or token resets `cursor` to 0 and marks all rows dirty, so a new server gets a full push.
- **WorkManager:** add `androidx.work:work-runtime-ktx` via `gradle/libs.versions.toml`. Add `SyncWorker` (CoroutineWorker or Worker) that calls the SyncEngine and returns `Result.retry()` on IO errors and `Result.success()` otherwise (401 → success + status "Unauthorized").
  - Hourly: `enqueueUniquePeriodicWork("cloud-sync-hourly", UPDATE, PeriodicWorkRequest(1h), NetworkType.CONNECTED)` when the switch is on; cancel it when off. Re-ensure it at app start if `hourly` is true.
  - Immediate: `enqueueUniqueWork("cloud-sync-now", REPLACE or KEEP, OneTimeWorkRequest with CONNECTED)`. Use it for the Sync now button, Activity `onStart`/resume (foreground), and editor close (Done/Back after the save completes).
  - Don't trigger on every keystroke or on `onPause` autosave.
- **Manifest:** add `<uses-permission android:name="android.permission.INTERNET"/>`. Cleartext stays disabled (Vercel is HTTPS).
- **R8:** release minify is on. Make sure the WorkManager worker class survives; WorkManager ships its own rules, but verify the release build runs.

### AGENTS.md (`/Users/susuresh/genie/notes/AGENTS.md`, outside Git)
Update the relevant lines:
- Persistence: schema v3; upgrade from older versions wipes data (user-approved).
- Retention rules: cloud sync to the user's own Vercel server is now allowed; accounts are still not allowed.
- Mention the server folder location and the `SYNC_TOKEN` handling.
- Remove or adjust the "never drop/rebuild" wording.

## Relevant Files
App (under `app/src/main/java/com/example/notes/` unless noted):
- `DatabaseHelper.kt`: schema (L34–41 notes, L160–168 tasks), `onUpgrade` (L47–53), mutation methods `insertNote` L56, `updateNote` L116, `appendNote` L126, `deleteNotes` L140, `insertTask` L172, `updateTask` L204, `setTaskCompleted` L214, `deleteTask/deleteTasks` L221/225, `saveTaskDraft` L230, timestamp allocation L245–262. Short-lived instances via `DatabaseHelper(context).use {}`.
- `MainActivity.kt`: data-change listener ~L87, list nav resume ~L148, `ListContent` ~L208, settings wiring L402–404, resume ~L419, `load()` ~L489.
- `NoteScreen.kt` (save L219–231, replacement-ID logic) and `TaskScreen.kt` (L115–124): hook for "sync after editor close".
- `ui/ShellComponents.kt`: `FontSettingsDialog` L65 (has "Keyboard shortcuts" action L75), `TopRightFontSettings` L155.
- `app/src/main/AndroidManifest.xml` (`allowBackup` L7), `res/xml/backup_rules.xml`, `res/xml/data_extraction_rules.xml`.
- `app/build.gradle.kts` L49–64, `gradle/libs.versions.toml` L14–25.
- Tests: `app/src/androidTest/java/com/example/notes/FoundationDatabaseTest.kt` (1→2 upgrade tests L27, L71, L120–151) and `NotePersistenceRegressionTest.kt` (unsupported 1→3 at L112, replacement-ID L145). These encode the old migration rules and must be rewritten for v3 wipe semantics.
- Reference only: `/Users/susuresh/genie/overcast-dev` (`api/*.ts` Vercel function pattern, `AGENTS.md` L12–13 on deployment).

## Acceptance Criteria
1. `notes-backup-server/` exists as its own git repo with `api/sync`, `public/index.html` (+js), `schema.sql`, `package.json`, `README.md`, and `.gitignore` covering `.sync-token`, `.vercel`, `node_modules`, `.env*`.
2. `POST /api/sync` returns 401 without the correct bearer token, 400 on malformed input, and otherwise applies LWW (an older `updated_ms` never overwrites a newer one) and returns rows with `seq > cursor` plus a new cursor.
3. The web page lets a user enter the token and then list/create/edit/delete notes and list/create/edit/toggle/delete to-dos via `/api/sync`. Note text is rendered as text, never as HTML.
4. Deployment attempted. Either a live URL is reported with `SYNC_TOKEN` + `DATABASE_URL` set, or exact remaining manual steps are in README and the report. The token is never printed.
5. App DB is version 3. Fresh install creates the v3 schema. Upgrading a v1 or v2 DB results in empty v3 tables (no crash). Unsupported paths still throw.
6. Every local insert/update/append/complete marks the row dirty with a new `updated_ms`. Every delete writes a tombstone. Blank notes are never pushed.
7. Sync pushes dirty rows/tombstones, applies pulled rows by LWW, keeps rows edited during a sync dirty, saves the cursor, and refreshes the open list.
8. "Cloud sync" dialog reachable from `FontSettingsDialog` with URL, masked token, hourly switch, Sync now, and status line. Settings persist across restarts. The prefs file is excluded from Android backup.
9. Hourly periodic work is scheduled only when the switch is on (network constraint). One-time sync runs on Sync now, on app foreground, and after editor close when configured. Nothing runs when unconfigured.
10. INTERNET permission added. WorkManager is the only new app dependency. No HTTP library added.
11. Existing behaviors still work: quick-capture intents, shortcuts, blank-note deletion, Done/Back/onPause autosave, replacement-ID reinsertion, checkbox toggling, font/theme persistence.
12. AGENTS.md updated as described.

## Tests to Add/Run
- **Host unit tests** (`app/src/test`): pure logic, if extracted. JSON encode/decode of a change/item, and the "should apply remote" LWW decision (newer applies, older/equal ignored, tombstone ≥ remote blocks insert). Keep the logic in a small pure function so it's host-testable.
- **Instrumented** (`androidTest`, **emulator-5560 only**):
  - Rewrite the upgrade tests: a seeded v1 and a seeded v2 DB → open → version 3 with empty notes/tasks and the new columns present. Unsupported downgrade still throws.
  - `DatabaseHelper` sync helpers: insert sets `sync_id`/dirty; update bumps `updated_ms`; delete writes a tombstone; `markClean` with a stale `updated_ms` leaves the row dirty; `applyRemote` insert/update/delete/ignore-older; blank note excluded from `dirtyRows()`.
  - Make the replacement-ID regression test and other existing tests pass under v3.
- **Server:** a small Node test script (e.g. `node --test`) for input validation and auth rejection. Mock the DB, or test the validator as a pure function. Optional smoke test with `curl`-equivalent `fetch` against the deployed URL if deploy succeeded (401 without token; empty sync with token).
- **Run:**
  ```sh
  ./gradlew :app:assembleDebug :app:assembleRelease :app:lintDebug :app:lintRelease :app:testDebugUnitTest :app:testReleaseUnitTest
  ANDROID_SERIAL=emulator-5560 ./gradlew :app:connectedDebugAndroidTest
  bash ../runtime-audit/phase-g/run-process-tests.sh
  ```
  Report pass/fail. Then update-install the debug APK on emulator-5558 (`adb -s emulator-5558 install -r`; this will wipe notes via the v3 upgrade, which the user approved). Don't uninstall.
- No visual/browser verification. The user does that.

## Scope Guardrails
- No whole-DB file backup/restore, no Vercel Blob.
- No accounts, multi-user support, OAuth, conflict-copy UI, or merge UI.
- No search, rich text, attachments, scheduling, push/realtime, or service worker.
- No React/Vite/Next on the server. Vanilla page only.
- Don't change note title/content split rules, checkbox marker semantics, keyboard shortcuts, quick-capture intents, or list sort order.
- Don't sync on every keystroke or on `onPause`.
- Don't touch release signing config/keystore. Never print or commit `SYNC_TOKEN` or `DATABASE_URL`.
- Don't modify overcast-dev.
- Don't commit or push in either repo unless asked; `git init` of the new server folder is fine.

## Open Questions & Risks
- **Deploy may stall** on interactive `npx vercel login` and Neon Marketplace provisioning (which may need the dashboard). Fallback: README steps.
- **LWW relies on device clocks**; heavy clock skew between phone and server/browser can pick the wrong winner. Accepted.
- **Open editor vs incoming remote change:** the editor doesn't live-refresh. Saving later overwrites the remote edit (the phone's timestamp is newer). Accepted.
- **Plain-text token in SharedPreferences** (excluded from backup). Acceptable for a single-user personal app.
- **Wipe on upgrade** erases existing local data on every device that updates. User confirmed.
- Vercel function body limit (~4.5 MB): mitigated by ≤500-change chunks.

## Implementation Task List
- [ ] Server: scaffold `notes-backup-server` (git init, package.json, .gitignore, schema.sql).
- [ ] Server: `api/sync` with auth, validation, LWW upsert, and cursor pull. Add validator/auth tests.
- [ ] Server: `public/index.html` + `app.js` web CRUD page.
- [ ] Server: README. Generate the token into `.sync-token` (0600).
- [ ] Server: attempt deploy (`npx vercel` link new project, Neon integration, env vars, `--prod`). Record the URL or the blockers.
- [ ] App: `DatabaseHelper` v3 schema, wipe-upgrade, sync columns on all mutations, tombstones, and sync helpers + `applyRemote`.
- [ ] App: rewrite the affected upgrade/regression instrumented tests and add sync-helper tests.
- [ ] App: `SyncEngine` (HttpURLConnection + org.json, lock, chunking, status, data-change notify) + pure LWW function with host tests.
- [ ] App: WorkManager dependency, `SyncWorker`, hourly/periodic + one-time scheduling, and triggers (foreground, editor close, button).
- [ ] App: "Cloud sync" dialog from `FontSettingsDialog`, plus prefs and URL/token-change reset.
- [ ] App: INTERNET permission and backup-rule exclusions.
- [ ] Run the build/lint/unit/instrumented/process tests and install on emulator-5558.
- [ ] Update `/Users/susuresh/genie/notes/AGENTS.md`.
- [ ] Report: changed files, test results, deploy status/URL (no secrets), remaining manual steps.
