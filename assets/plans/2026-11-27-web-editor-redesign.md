# Web editor redesign (React + shadcn/ui, light/dark)

## Overview
This plan rebuilds the web editor in `/Users/susuresh/genie/notes/notes-backup-server` (live at https://notes-six-sable.vercel.app). The server is Git-connected, so every push to `main` deploys it.

The current page is plain HTML/JS (`public/index.html` + `public/app.js`). It becomes a React app with:
- a minimal, refreshed look,
- a left sidebar holding all navigation and actions,
- a list-detail notes editor that autosaves,
- a Light/Dark/System theme toggle.

The server API (`POST /api/sync`) and the Android app stay unchanged.

This plan supersedes the "vanilla page only / no React" guardrail in `2026-11-27-cloud-sync-vercel.md`. Everything else in that plan still holds.

## Business & UX Decisions
- **React + Vite + TypeScript + Tailwind + shadcn/ui.** Chosen over MUI and Material Web:
  - The user's new skills (`shadcn-ui`, `taste-design`) target it directly.
  - It gives a minimal look and a ready-made dark-mode pattern.
  - The component code lives in the repo.
  - MUI is heavier and mostly Material 2. Material Web is in maintenance mode and lacks the layout pieces we need.
- **Design produced as DESIGN.md → code. No Stitch.**
  - The implementer loads the `taste-design` skill and writes `DESIGN.md` covering tokens, type, spacing, radius and motion.
  - It then loads the `shadcn-ui` skill and builds the UI from that file.
  - Style: minimal, Lato font (matching the Android app's default), a neutral palette with one restrained accent, and a near-black dark surface (echoing the app's pure-black dark mode). Motion is subtle.
- **Layout: left sidebar + list-detail.** The user explicitly wants all controls in the left panel. The sidebar holds, top to bottom:
  - the app name,
  - **Notes** and **To-dos** nav items, each with a count,
  - a **New** button (a new note or to-do, depending on the section),
  - **Refresh**, with a "Synced hh:mm" / error status line,
  - a **Light / Dark / System** theme toggle,
  - **Sign out**.

  On narrow screens (< md) the sidebar collapses behind a menu button into a shadcn `Sheet`.
- **Notes view:**
  - The middle column lists notes, newest first, showing title, a one-line preview and the relative time.
  - The right pane is the editor: one textarea, where the first line is the title and the rest is the content (same split rule as the app: trim the first line, trim the rest).
  - Show an empty state when nothing is selected.
- **Autosave** (user chose it over an explicit Save):
  - Push about 1000 ms after typing stops.
  - Also flush immediately when switching notes or sections, on Refresh, on Sign out, and on `visibilitychange`→hidden.
  - Show a small status in the editor header: "Saving…" / "Saved" / "Not saved – retry". On failure, keep the local text and retry on the next edit or a manual Refresh.
  - Accepted tradeoff: more versions get pushed, so a clash with a phone edit is more likely. Last-write-wins still decides.
- **Blank notes:**
  - A new note is created locally and **not pushed until it has non-blank text**.
  - If an already-synced note becomes blank and the user leaves it, push it as `deleted:true`. This mirrors the app's rule that a blank note is deleted.
- **Delete:** a delete button in the note editor header and on each to-do row. Notes need a confirm (shadcn `AlertDialog`); to-dos are deleted immediately.
- **To-dos view:**
  - A single list with incomplete items first and completed items below (muted, struck through).
  - Clicking the checkbox toggles completion and pushes immediately.
  - Clicking the text edits it inline. Enter or blur saves, Escape cancels, and blank text on save deletes the to-do.
  - An "Add a to-do" input sits at the top. Enter adds the to-do and keeps focus in the input.
- **Theme:** Light / Dark / System. The default is System, the choice is stored in `localStorage` (`theme`), and it is applied via a `dark` class on `<html>`. A tiny inline script in `index.html` sets the class before first paint, so there is no flash.
- **Login:** keep the current flow. Show a centered card with a token field. Store the token in `localStorage` (`syncToken`). A 401 clears it and returns to the login card.
- **Refresh:** manual only (button), plus one load on start. No polling.

## Technical Decisions
- **Project structure** (all inside `notes-backup-server`, single `package.json`):
  - Keep `api/sync.js`, `lib/validate.js`, `schema.sql` and `test/validate.test.js` **unchanged**.
  - Delete `public/index.html` and `public/app.js`.
  - New `index.html` at the root, plus `src/` (`main.tsx`, `App.tsx`, `lib/api.ts`, `lib/theme.ts`, `components/…`, `components/ui/…` for the shadcn components), `vite.config.ts`, `tsconfig*.json`, `components.json` (shadcn), and `src/index.css` (Tailwind + CSS variables).
  - Vercel's Vite preset builds to `dist/` and still serves `api/*.js` as functions.
  - Make `vercel.json` (create it if needed) state `"framework": "vite"`, `"outputDirectory": "dist"` and a SPA fallback rewrite that **excludes `/api/`**, e.g. `{ "source": "/((?!api/).*)", "destination": "/index.html" }`.
- **Dependencies:**
  - Use the latest stable `react`, `react-dom`, `vite`, `@vitejs/plugin-react` and `typescript`.
  - Tailwind v4 via `@tailwindcss/vite`.
  - Whatever shadcn components pull in (Radix primitives, `lucide-react`, `clsx`, `tailwind-merge`, `class-variance-authority`).
  - `@fontsource/lato` (self-hosted, so the font needs no Google Fonts request).
  - No state, query or router library. Plain React state is enough.
- **Scripts:**
  - `dev` = `vite`
  - `build` = `tsc -b && vite build`
  - `test` = the existing `node --test` command, unchanged

  For local development, the README should say to use `npx vercel dev`, which runs `/api` and Vite together.
- **API client** (`src/lib/api.ts`):
  ```ts
  type Item = { id: string; kind: 'note'|'task'; title: string; content: string; text: string;
                completed: boolean; updated_ms: number; deleted: boolean };
  async function sync(token: string, changes: Item[], cursor = 0): Promise<{cursor:number; more:boolean; items:Item[]}>
  ```
  - Load uses `cursor: 0`, loops while `more`, then filters out deleted items.
  - Each push sends a full item with `updated_ms: Date.now()`. New items get `crypto.randomUUID()`.
  - Merge returned items into local state by id, keeping the higher `updated_ms`.
  - Respect the server's limits, which are already in `lib/validate.js`.
- **Autosave implementation:**
  - Keep a per-note debounce timer and a `pending` map. `flush()` pushes all pending notes in one request.
  - Call `flush()` from the triggers listed in UX.
  - Never send overlapping requests. Chain them on a single promise queue.
- **Security:** render all user text as text only. Never use `dangerouslySetInnerHTML`. Never log the token.
- **Accessibility:**
  - Labeled controls, and visible focus rings (shadcn defaults).
  - Theme toggle is a radio group, with an `aria-label` on icon buttons.
  - Keyboard: Tab order works across sidebar → list → editor. Ctrl/Cmd+S forces a flush (harmless alongside autosave).

## Relevant Files
- `notes-backup-server/api/sync.js` — API contract (do not change).
- `notes-backup-server/lib/validate.js` — input limits and auth (do not change).
- `notes-backup-server/public/index.html`, `public/app.js` — current UI to replace. Reuse its behavior (login, sort order, split rule) as the reference.
- `notes-backup-server/package.json`, `README.md`, `.gitignore` — update; add `dist` to `.gitignore`.
- Skills to load: `taste-design` (for DESIGN.md) and `shadcn-ui` (component setup and usage).

## Acceptance Criteria
1. `DESIGN.md` exists in `notes-backup-server` and describes the tokens/type/spacing actually used: Lato, neutral palette + one accent, light and near-black dark values.
2. The web UI is React + Vite + TS + Tailwind + shadcn/ui. `public/app.js` and the old `public/index.html` are gone.
3. The left sidebar contains Notes/To-dos nav with counts, New, Refresh + sync status, the Light/Dark/System toggle, and Sign out. On narrow widths it collapses into a Sheet.
4. Notes are shown as a list-detail view. Editing autosaves about 1 s after typing stops and flushes on switch/refresh/sign-out/hide. The status shows Saving/Saved/error. Blank new notes are never pushed, and a synced note left blank is pushed as deleted. Note delete asks for confirmation.
5. To-dos: add, inline edit, toggle and delete all push to `/api/sync`. Incomplete to-dos sort first.
6. The theme defaults to System, persists in localStorage and applies with no flash on reload.
7. A 401 returns to the login card and clears the stored token. No `dangerouslySetInnerHTML` anywhere.
8. `/api/sync`, `lib/validate.js` and the API contract are unchanged. `npm test` passes and `npm run build` succeeds with no TS errors.
9. Changes are committed (clean message, personal identity already configured) and pushed to `origin main`. The Vercel production deployment succeeds. A smoke test of production returns 200 for `/`, and `POST /api/sync` without a token returns 401.

## Tests to Add/Run
- `npm test` (existing validator tests must still pass).
- `npm run build` (type-check + Vite build).
- Optional small unit test as a pure function with `node --test`, or skip it if it needs tooling: the note title/content split and the "should push / delete-on-blank" decision. Keep it tiny, or skip it and note that in the report.
- After pushing, check that the deployment is Ready (`npx vercel ls` or inspect), then run the production smoke test: `GET /` returns 200 and contains the root div; `POST /api/sync` without a token returns 401.
- **No visual/browser verification.** The user will check the UI by hand.

## Scope Guardrails
- Don't change `api/`, `lib/`, `schema.sql`, the DB, env vars or the Vercel project settings, beyond `vercel.json` build/rewrite config.
- Don't touch the Android app (`/Users/susuresh/genie/notes/Notes`).
- No new features: no search, tags, markdown rendering, rich text, sharing, accounts, polling or realtime.
- No router, state, query or analytics libraries. No Google Fonts CDN.
- Never print or commit `.sync-token`, `DATABASE_URL` or the token value. Never force-push. Use `gh` for nothing.
- The SPA rewrite must not catch `/api/*`.

## Open Questions & Risks
- Autosave raises the chance of last-write-wins clashes with phone edits. Accepted.
- Vercel framework detection: a wrong `outputDirectory` or rewrite would break `/` or `/api`. The smoke test covers this.
- If shadcn CLI init is interactive, the implementer may hand-write `components.json` and the components following the `shadcn-ui` skill.

## Implementation Task List
- [ ] Load the `taste-design` skill and write `DESIGN.md` (minimal, Lato, neutral + one accent, light/near-black dark).
- [ ] Scaffold Vite + React + TS + Tailwind v4 + shadcn/ui in `notes-backup-server`. Add `vercel.json` and `.gitignore` `dist`.
- [ ] Load the `shadcn-ui` skill and add the needed components (button, input, textarea, checkbox, sheet, alert-dialog, toggle-group/radio, scroll-area, separator, tooltip as needed).
- [ ] Theme provider plus the no-flash inline script and the Light/Dark/System toggle.
- [ ] API client with the load loop, merge-by-`updated_ms` and serialized push queue.
- [ ] Login card and 401 handling.
- [ ] Sidebar (nav, counts, New, Refresh + status, theme, Sign out) and the mobile Sheet.
- [ ] Notes list-detail with debounced autosave, flush triggers, blank rules and delete confirm.
- [ ] To-dos list (add, inline edit, toggle, delete, sort).
- [ ] Remove `public/index.html` and `public/app.js`. Update the README (stack, `npx vercel dev`, build).
- [ ] Run `npm test` and `npm run build`.
- [ ] Commit, push to `main`, confirm the deployment and run the production smoke test.
- [ ] Report: files, test/build results, deploy URL/status, anything skipped.
