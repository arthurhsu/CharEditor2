# CharEditor v2 — Architecture & Implementation Plan

> Line width convention: all docs and source files stay `<= 135` chars/line (enforced via `.editorconfig`, `ktlint`, and a doc
> line-length Gradle check).

---

## 1. Executive Summary

CharEditor v2 is a finger-first Android calligraphy vector editor built for **Android Tablets** and **Android Desktop**. It
replaces the fragmented v1 workflow (Android finger capture -> desktop emulator/web fine-tuning -> manual Drive-to-GitHub copy)
with one cohesive studio while maintaining **100% data compatibility** with
[`arthurhsu/calligraphy`](https://github.com/arthurhsu/calligraphy) and leaving that repository's structure untouched.

### 1.1 How v2 Solves Core Pain Points

- **Excessive finger points & trial-and-error pruning:**
  High-frequency touch capture + **corner-preserving spline auto-simplification** on pointer release, an interactive **Simplify
  slider** with ghost overlay, and **"Prune 1 safest point"** (plus glyph-wide batch optimize in Phase 4).
- **Hard to fine-tune with fingers (tiny 4px hit target, fingertip occlusion):**
  Pinch-zoom (1x–6x) & pan, zoom-scaled hit targets (`>= 24dp`), **floating magnifier loupe** (touch only), **relative drag** +
  lift-jitter stabilization, **tap-on-curve to insert a node**, touch **Delete Node** action, ±1px/±5px **micro-nudge D-pad**,
  plus mouse/keyboard precision on Android Desktop.
- **Confusing 3-Scope (`Char`/`Glyph`/`Stroke`) + mode checkbox + split undo stacks:**
  3 intuitive tool modes (**Draw**, **Select/Transform**, **Node Edit**) with direct-manipulation handles and a **unified Undo/Redo**
  stack.
- **Manual Drive download -> `git commit/push` -> delete from Drive:**
  **GitHub (`arthurhsu/calligraphy`) as single source of truth** + local Room cache + optional Drive `stage/` for cross-device drafts
  + **Batch PR Publish Queue** (mark characters *Ready to Publish*, review a visual contact sheet of ~10–20 characters, submit one
  atomic Pull Request, and safely clean up Drive `stage/` drafts only after verified merge).
- **v1 bugs & debt (`rotate()` math bug, shallow glyph clone, deprecated GoogleSignIn, laggy SVG re-parse):**
  Native Compose `Canvas` sharing the exact `512x512` cubic Bézier math, fixed snapshot-based transforms, modern Auth, and fast
  automated JVM + Robolectric tests.

### 1.2 v1 Features Dropped or Replaced (For Explicit Sign-Off)

| v1 Feature / Behavior | v2 Action | Replacement / Rationale |
| --- | --- | --- |
| Google Drive `CharEditor/data/` mirror reads | **Dropped** | GitHub `arthurhsu/calligraphy` is SoT (no stale mirror). |
| `SVGImageView` / `androidsvg` re-parse | **Replaced** | Native Compose `Canvas` via `SplineMath(dots)` (zero lag, WYSIWYG). |
| 3-Scope UI + draw/edit toggle checkbox | **Replaced** | 3 tool modes (`Draw`, `Select/Transform`, `Node Edit`) + glyph chips. |
| 3 separate `ActionQueue` undo/redo stacks | **Replaced** | Single unified immutable `UndoRedoHistory` clearing redo on branch. |
| Hardcoded `512dp` + `100dp`/`200dp` views | **Replaced** | Resizable Tablet/Desktop layout + 3 previews (`36dp`/`72dp`/`140dp`). |
| Append-only `+30,+30` add-point button | **Replaced** | Tap anywhere on a stroke spline to insert a node directly on curve. |
| Legacy `GoogleSignIn` (`play-services-auth`) | **Replaced** | Google Identity Services `AuthorizationClient` (`DRIVE_FILE` scope). |

---

## 2. Data Model & Strict v1 Compatibility Contract

### 2.1 JSON Schema & Serialization Rules
- **Coordinate space:** `512 x 512` integer grid (`Pt(x: Int, y: Int)`), valid coordinates `0..511` (verified against v1 &
  `arthurhsu/calligraphy` golden fixtures in `app/src/test/resources/fixtures/` during Phase 1B).
- **Strict v1 schema:**
  - `code`: uppercase 4-hex BMP codepoint (`4000`–`9FFF`, e.g., `"4E8C"`).
  - `text`: single CJK character (e.g., `"二"`).
  - `glyphs[]`: `{ "tags": [...], "strokes": [...] }`.
  - `strokes[]`: `{ "dots": [x0, y0, ...], "splines": ["M x1 y1 C px1 py1 px2 py2 x2 y2", ...] }`.
- **`kotlinx.serialization` settings (`CharacterJsonCodec`):**
  - `encodeDefaults = true` (empty `tags` or `strokes` arrays are always emitted, matching v1).
  - `ignoreUnknownKeys = true`; defensive decoder accepts legacy float-formatted `dots` (e.g., `123.0` -> `123`) and normalizes
    empty `glyphs: []` in the editor to one default `["楷"]` glyph.
  - Canonical property ordering (`code`, `text`, `glyphs` -> `tags`, `strokes` -> `dots`, `splines`) and deterministic formatting
    matching existing `arthurhsu/calligraphy` JSON files (verified in Phase 1B) for clean GitHub PR diffs.
  - All content hashes (`SHA-256`) are computed over the canonical UTF-8 bytes produced by `CharacterJsonCodec`.
- **Upstream repo integrity:** `arthurhsu/calligraphy` layout remains untouched — only `data/{4..9}/{CODE}.json` files are added or
  updated. No manifest, tag index, or metadata files are ever committed upstream.

### 2.2 Spline Math, Edge Cases & Visual Rendering Parity
- **Canonical source of truth:** `CalligraphyCanvas`, previews, and JSON export all compute splines from `SplineMath(dots)` so
  rendered geometry and persisted `splines` can never drift out of sync.
- **Exact spline rules (verified against v1 `arthurhsu/CharEditor` source/fixtures in Phase 1B):**
  - Consecutive duplicate adjacent points (`Pt(x, y) == prev`) are deduplicated on capture/edit so the Thomas matrix stays nonsingular.
  - `n == 0` or `n == 1`: `splines = []` (no degenerate SVG curve emitted).
  - `n == 2` (`(x0, y0), (x1, y1)`): single straight cubic Bézier `"M x0 y0 C x0 y0 x1 y1 x1 y1"` (verified against v1 fixtures).
  - `n >= 3`: natural cubic Bézier interpolation (Thomas algorithm), emitting `n - 1` `"M x1 y1 C px1 py1 px2 py2 x2 y2"` strings.
- **Number formatting:** `Locale.US`, compact `#.##` (no trailing `.0`/`.00`, no locale comma), normalizing `-0` (`abs(v) < 0.005`)
  to `"0"`.
- **Transform precision & boundary guards (`TransformMath`):**
  - Move, scale, and rotate always compute from an immutable **gesture-start snapshot** in `Double` math and round to `Int` once
    per frame/commit — preventing cumulative rounding drift.
  - **Translate clamping:** Clamp `(dx, dy)` to selection bounding-box margins `[-minX, 511 - maxX]` and `[-minY, 511 - maxY]` so
    dragging a stroke against the canvas border never squishes its shape.
  - **Scale/Rotate guards:** Handle zero-width/zero-height bounding boxes (pure horizontal/vertical strokes) safely, enforce a
    minimum scale floor (`>= 4px` span) to avoid collapsing points, and clamp rotated/scaled coordinates to `0..511`.
- **Visual rendering parity:** `CalligraphyCanvas` and Multi-Size Previews match v1 / `https://arthurhsu.github.io/calligraphy`
  stroke width (in `512` space), `StrokeCap.Round`, and `StrokeJoin.Round` (exact constants verified in Phase 1B).

### 2.3 Categorized Tags (3 Mutually Exclusive Groups)
Tags remain the exact 8 strings, presented as 3 single-select categories in the UI:
1. **Script Style (書體)** *(1 active, default `楷`)*: `楷` (楷書) | `行` (行書) | `草` (草書)
2. **Variant (變體)** *(0 or 1 active)*: `異` (異體字) | `日` (日文寫法) | `簡` (簡體字)
3. **Quality (品質)** *(0 or 1 active)*: `優` (優良) | `改` (需改正)

Existing JSON files with arbitrary tag arrays deserialize cleanly without crashing; editing tags enforces category exclusivity.

---

## 3. Storage, Sync & Batch PR Architecture

```text
  +----------------------+    2-Step Trees + SHA Raw     +------------------------------+
  |  GitHub Repository   | ----------------------------> |  Local Room DB & File Cache  |
  | arthurhsu/calligraphy| <---------------------------- |  (Drafts, PR batches/hashes, |
  |  data/{4..9}/*.json  |  Batch PR (10-20 chars, PAT)  |   local tag index, word.txt) |
  +----------------------+                               +--------------+---------------+
                                                                        |
                                                                        | Sync stage/ drafts
                                                                        | (SHA-256 guarded)
                                                                        v
                                                         +------------------------------+
                                                         |   Google Drive (Optional)    |
                                                         |   CharEditor/stage/*.json    |
                                                         |   CharEditor/word.txt        |
                                                         | (Tablet <-> Desktop resume;  |
                                                         |  hash-safe cleanup on merge) |
                                                         +------------------------------+
```

### 3.1 Room Schema & Migration Contract
All 5 Room entities are created upfront in Phase 2A (`version = 1`, `exportSchema = true`). Any future schema change requires an
explicit Room `Migration`; **`fallbackToDestructiveMigration` is strictly forbidden** so upgrades never wipe local drafts:
- `DraftEntity(code PK, text, jsonBody, status, localContentSha256, dirty, driveFileId, remoteSha256, updatedAt)`
- `CachedCharEntity(code PK, text, gitHubBlobSha, jsonBody nullable, tagsCsv nullable, cachedAt)` — `jsonBody != null` drives the
  `"Indexed X / Y GitHub chars"` coverage counter.
- `WordPriorityEntity(code PK, text, priorityRank)`
- `PrBatchEntity(batchId PK auto, branchName UNIQUE, commitSha, prNumber nullable, status, createdAt)` — `status` in
  `CREATING | OPEN | MERGED | CLOSED`.
- `PrBatchItemEntity(batchId, code, PK(batchId, code), submittedContentSha256, cleanupStatus)` — `cleanupStatus` in `PENDING | DONE`.

### 3.2 Character Lifecycle State Machine & PR Reconciliation
Every local character has a `CharStatus` (`PUBLISHED`, `DRAFT`, `READY_TO_PUBLISH`, `PR_OPEN`):
- **Entry & Editing:**
  - Creating a new char (not yet on GitHub `master`) or editing a `PUBLISHED` char creates/updates `DraftEntity` as `DRAFT`
    (`dirty = true`).
  - `DRAFT` --(Mark Ready)--> `READY_TO_PUBLISH`; `READY_TO_PUBLISH` --(Unmark OR Edit)--> `DRAFT`.
  - **Single-Active-PR Guard:** If a character belongs to an `OPEN` or `CREATING` `PrBatchItemEntity`, it **cannot** be queued into
    a second concurrent PR until that PR is merged or closed (shown in UI and blocked in `PublishQueueDialog`).
  - Editing a `PR_OPEN` character transitions `DraftEntity.status` to `DRAFT` (`dirty = true`) while preserving its `OPEN`
    `PrBatchItemEntity` so post-PR edits are never lost.
- **PR Reconciliation** (polled via `GET /pulls/{prNumber}` on foreground refresh and manual refresh in `PublishQueueDialog`):
  - **PR `CLOSED` (unmerged):** Mark `PrBatchEntity` `CLOSED`, set its items `cleanupStatus = DONE`, and transition any item still
    in `PR_OPEN` -> `DRAFT`.
  - **PR `MERGED`:** Mark `PrBatchEntity` `MERGED`. For each item with `cleanupStatus == PENDING`:
    1. If Drive is linked, execute a **live** `files.get(fileId, fields="sha256Checksum,trashed")` right before deletion (`404` or
       `trashed == true` counts as already deleted; offline/transient errors leave `cleanupStatus = PENDING` for retry on reconnect).
    2. Delete Drive `stage/{CODE}.json` and clear `DraftEntity` (`PUBLISHED`) **only if** both `DraftEntity.localContentSha256` and
       live Drive `sha256Checksum` match `submittedContentSha256` (when Drive is unlinked, check `localContentSha256` only).
    3. If either hash differs (character was re-edited after PR submission), set `cleanupStatus = DONE`, keep the newer edit safely
       as `DRAFT`, and show a non-destructive notice.

### 3.3 GitHub (`arthurhsu/calligraphy`, `master`) Read & Batch PR Protocol
- **Reliable Tree Indexing (Phase 3A):** Two-step non-recursive Trees API fetch (`data` -> `data/4`..`data/9`, max 4,096 BMP files
  each, verifying `truncated == false`), using `ETag` / `If-None-Match` (`304` costs 0 rate-limit points) and PAT auth when set.
- **Zero CDN Staleness:** Raw character JSON is fetched pinned to the latest known `master` commit SHA
  (`https://raw.githubusercontent.com/arthurhsu/calligraphy/{commitSha}/data/{d}/{CODE}.json`), bypassing Fastly's ~5-minute cache.
- **Local Tag Index:** Tag filtering runs strictly on Room (`CachedCharEntity` + `DraftEntity`), leaving `arthurhsu/calligraphy`
  untouched and showing index coverage (`"Indexed 42 / 2,150 GitHub chars"`). An optional one-request **Full Local Index Sync**
  using commit-pinned ZIP (`https://codeload.github.com/arthurhsu/calligraphy/zip/{commitSha}`) streamed via stdlib
  `java.util.zip.ZipInputStream` (with entry-size and path-traversal checks, zero extra dependencies) is added in **Phase 4C**
  alongside Component Import.
- **PAT Secret Storage & Diagnostics:**
  - Fine-Grained PAT scoped strictly to `arthurhsu/calligraphy` (`Contents: Read & Write`, `Pull requests: Read & Write`).
  - Encrypted via **DataStore + `AndroidKeyStore` AES-256-GCM** (no deprecated `EncryptedSharedPreferences`), excluded from Auto
    Backup in `data_extraction_rules.xml` (`datastore/`). `KeystoreCipher` catches `AEADBadTagException` /
    `KeyPermanentlyInvalidatedException`, clears the invalid secret, and prompts re-entry rather than crashing.
  - `SettingsDialog` includes a **"Test PAT"** button checking `GET /user`, `GET /repos/arthurhsu/calligraphy`
    (`permissions.push == true`), and PR read access; missing `Pull requests: Write` yields actionable remediation on `POST /pulls`
    `403`.
- **Idempotent Batch PR Publish (Target 10–20 Characters per PR):**
  - Tapping **Mark Ready** queues the character (live badge counter, e.g., `12 ready`).
  - `PublishQueueDialog` shows a **Visual Contact Sheet Grid** of queued characters (thumbnails, tags, stroke/point counts; tap any
    tile to jump back and fix before submitting).
  - Tapping **Create PR** executes an idempotent Git Data API commit:
    1. Persists `PrBatchEntity(status = CREATING, branchName = chareditor/batch-YYYYMMDD-HHMMSS)` before mutating GitHub.
    2. Reads `master` HEAD SHA & base tree SHA, uploads one blob per char, builds one Git tree touching only
       `data/{firstHex}/{CODE}.json`, creates one commit, and creates the branch ref (appending a 4-hex suffix on `422` collision).
    3. Opens a Pull Request against `master` with a Markdown table (`Code | Char | Glyphs | Tags | Strokes | Points | New/Updated`).
    4. On timeout/retry of a `CREATING` batch, queries `GET /pulls?head=arthurhsu:{branchName}&state=open` to attach an already-created
       PR instead of duplicating it; on deterministic `403`/`5xx` from `POST /pulls`, best-effort deletes the orphaned branch and
       resets items to `READY_TO_PUBLISH`.
    5. Transitions items to `PR_OPEN` on `201 Created` and provides links to the GitHub PR and
       `https://arthurhsu.github.io/calligraphy`.

### 3.4 Google Drive (`CharEditor/stage/` & `word.txt`) & Conflict Safety
- Reuses `applicationId = "com.resomi.chareditor"` and authenticates with Google Identity Services **`AuthorizationClient`**.
- **OAuth Scope & GCP Setup:** Uses non-sensitive `DriveScopes.DRIVE_FILE`, allowing the GCP OAuth consent screen to run `"In
  production"` (without CASA restricted-scope verification) so refresh tokens do not expire every 7 days. Because `DRIVE_FILE` only
  exposes files/folders created by the same OAuth client, the app persists its verified `stageFolderId` in `PrefsDataStore` (never
  silently creating a duplicate `CharEditor/` folder alongside a manually created one) and offers one-time Android Storage Access
  Framework (SAF) import for legacy v1 `stage/` JSONs or `word.txt`.
- **Simple Conflict & Non-Resurrection Rules:**
  - Sync triggers: pull Drive `stage/` on app launch/resume; push locally `dirty` drafts on explicit **Sync Now** or debounced
    background save.
  - Only locally `dirty` drafts are pushed to Drive. If a clean (`dirty == false`) local draft's remote `stage/` file no longer
    exists on Drive, drop the local draft cleanly (preventing deleted drafts from resurrecting).
  - If `dirty == true` and live Drive `sha256Checksum != remoteSha256`, prompt a clean 2-choice dialog: **Keep Local** or **Use
    Drive**.
- Includes **Export JSON / Share ZIP** fallback for manual backup anytime.

### 3.5 Frequency-Prioritized Character Queue (`word.txt`)
- **Format spec:** UTF-8 text (optional BOM stripped); extracts distinct BMP CJK characters in `U+4000..U+9FFF` in order of first
  appearance (ignoring whitespace, newlines, and `#` comment lines; storing 0-based `priorityRank` in `WordPriorityEntity`).
- Local SAF import of `word.txt` lands in **Phase 3A** so the Priority Queue works standalone; Drive `CharEditor/word.txt` sync
  layers on top in **Phase 3C**.
- Cross-referencing `word.txt` against GitHub `data/4..9` and local drafts produces an ordered **"Next to Create"** priority queue
  (highest-frequency missing characters first, optional "random from top N" pick, and coverage progress counter).

---

## 4. Finger-First & Android Desktop UX Design

### 4.1 Tablet & Android Desktop Layout
Designed as a single cohesive landscape studio (`>= 600dp` width & `>= 480dp` height) with `android:resizeableActivity="true"` so
Android Desktop freeform windows resize cleanly without orientation-lock conflicts:
- **Left Rail:** Tool selector (`Draw`, `Select`, `Nodes`), `Undo`/`Redo`, `Guides`, `Underlay`, **Sync Status / `Sync Now`**
  (local edits auto-save to Room on every committed edit and flush on `onStop`/char switch; tapping triggers immediate Drive push in
  Phase 3C or JSON export in Phase 2A), `Mark Ready` toggle, and `PR Queue (N)` badge.
- **Center Stage:** Maximized square `512x512` Compose `Canvas` with smooth zoom (1x–6x), pan, and zoom reset.
- **Right Studio Panel (Collapsible):**
  - Includes a simple collapse/expand toggle (auto-collapsing when window width `< 600dp` in split-screen Android Desktop windows,
    with no second layout tree or extra adaptive dependency).
  - Header: Character badge (`二 4E8C`), Open/New button, lifecycle chip (`Draft` / `Ready` / `PR #12`), glyph variant chips with tag
    badges (e.g., `#0 楷`, `#1 行 異`, `+`, `Duplicate`, `Delete` — blocked on last remaining glyph).
  - **Multi-Size Live Previews:** Simultaneous live renderings at **Small (`36dp`)**, **Medium (`72dp`)**, and **Large (`140dp`)**
    (plus ink/background contrast toggle) to verify optical balance at every scale.
  - Tabbed inspector: **Optimize / Transform**, **Tags**, **Strokes** (Phase 4A), **Browser** (Phase 3A; lightweight Open/New +
    Local Drafts dialog in Phase 2).

### 4.2 Unified Canvas Gesture Arbiter & Android Desktop Ergonomics
- **Single Pointer State Machine:** One Compose `awaitPointerEventScope` arbiter on `CalligraphyCanvas` coordinates all 1-pointer
  edits and 2-finger pinch-zoom/pan. Any uncommitted draw stroke cancels cleanly without polluting Undo history whenever pointer
  count becomes `>= 2`.
- **Input-Type-Aware Behavior (`PointerType.Touch` vs `PointerType.Mouse`):**
  - **Touch:** `>= 24dp` zoom-invariant hit radius, floating **Magnifier Loupe** in the opposite canvas corner during node drag,
    **relative drag** (preserves touch-down offset so the node never jumps under the fingertip), and **finger-lift stabilization**
    (drops final touch sample if within `<= 30ms` of release and delta `< 4px`).
  - **Mouse / Trackpad (Android Desktop):** Suppresses Magnifier Loupe, uses precise `~10dp` hit radius, hover highlights on nodes,
    segments, and transform handles, cursor-centered scroll-wheel zoom, and middle-drag or `Space`+drag pan.
- **Focus-Guarded Keyboard Shortcuts:** Wired via `onPreviewKeyEvent` on the editor root; suppresses single-key (`1`/`2`/`3`,
  `Space`), `Arrow`, and `Delete`/`Backspace` shortcuts whenever any editable `TextField` holds focus. Shortcuts: `Ctrl+Z` /
  `Ctrl+Shift+Z` (Undo/Redo), `1`/`2`/`3` (Draw / Select / Nodes), `Arrow` (`1px`) and `Shift+Arrow` (`5px`) nudge,
  `Delete`/`Backspace` (delete selected node or stroke), `Ctrl+0` (reset zoom).

### 4.3 Solving Finger Drawing & Point Optimization (Core Differentiator)
1. **Two-Stage Corner-Preserving Auto-Simplify on Release (`StrokeSimplifier`):**
   - Captures high-frequency pointer move samples (including historical Compose pointer changes).
   - **Stage 1 (Bounded Pre-Filter):** Corner-preserving **Ramer–Douglas–Peucker (RDP)** pre-filter starting at `0.75px`, doubling
     epsilon until `points.size <= 50` (guarantees fast bounds even on long cursive `草書` strokes).
   - **Stage 2 (Synchronous on Release — ~1–3ms for `<= 50` pts):** Detects sharp CJK corners (`turningAngle >= 60°`, post-Stage 1
     so multi-sample turns aren't missed, protecting `┐`, `亅`, `└`, `ㄥ`), then runs greedy spline-error reduction keeping
     endpoints and protected corners locked while iteratively removing the interior point causing the smallest curve shift
     (measured as max point-to-polyline distance over `K = 8` uniform `t`-samples per Bézier segment, default tolerance `~2.5px`).
   - Ephemeral `rawDots` is stored **only for the single currently active / just-drawn stroke** (never persisted to JSON; cleared on
     deselect, next stroke, or any manual node edit/insert/delete) so the Simplify slider recovers detail non-destructively without
     multi-stroke index-desync hazards.
2. **Interactive "Optimize Points" Tool (No More Trial-and-Error):**
   - Select any stroke to open the non-destructive **Simplify bar** showing `9 pts -> 5 pts · max err 1.6px`, real-time **Tolerance
     Slider** with a faint **ghost overlay** of the baseline curve, and **"Prune 1 Safest Point"** (disabled when no removable
     interior points remain).
   - Phase 4 adds lowest-error node canvas ring highlighting and **"Optimize All Strokes in Glyph"**.
3. **Finger-Accurate Node Editing:**
   - Hit-test priority: `selected stroke node` > `selected stroke curve insert` (requiring `>= 12px` clearance in `512` space from
     existing nodes) > `other stroke` > `empty canvas`.
   - Tap anywhere along a selected stroke's spline to **insert a node** directly on the curve.
   - Explicit touch **Delete Node** button in the contextual bar (for 2-point strokes, offers to delete the stroke instead of
     leaving a degenerate 1-point stroke).
   - Optional `↑ ↓ ← →` (`1px` / `5px`) **micro-nudge D-pad** for selected node or selected strokes.
4. **Direct Manipulation in Select/Transform Mode:**
   - Tap (or Shift-tap on Desktop) to select one or more strokes; drag inside bounding box to move; drag corner/edge handles to scale
     (uniform or X/Y); drag top handle to rotate (gesture-start snapshot math). Drag-lasso and numeric popover arrive in Phase 4.

### 4.4 Additional Studio Tools
- **Unified Undo / Redo:** Single immutable snapshot stack (capped at 100 snapshots, storing `Character` + `activeGlyphIndex`,
  coalescing continuous drags/slider scrubs to one commit on release, clearing redo on new edits, resetting on char switch).
- **Configurable Canvas Guides:** Toggle 米字格, 九宮格, v1 concentric boxes (50/75/80/90/100%), and guide opacity.
- **Reference Underlay / Tracing Layer (Phase 4B):** Render a system-font character or pick a local photo (copied into persistent
  `filesDir/underlays/` scoped per character so Photo Picker URIs never expire and OS cache eviction never drops it; never
  serialized into JSON) with adjustable opacity, scale, and offset.
- **Stroke List & Order Panel (Phase 4A):** View strokes in order, tap to select, toggle ephemeral visibility (never serialized),
  drag to reorder, and play a **stroke-order animation** preview.
- **Smarter Component / Radical Import (Phase 4C):** Open any cached/GitHub character/glyph, pick *all* or *specific strokes*
  (e.g., 氵 or 木), and insert them into the current glyph (even when non-empty), pre-selected for immediate move/scale.
- **Character Browser & Priority Queue (Phase 3A):** `CharacterBrowserPanel` tab with **Priority Queue (`word.txt`)**, **Drafts &
  Ready (`stage`)**, and **GitHub (`data/`)**; search by char or hex code; local tag filtering with coverage counter.

---

## 5. Technical Architecture & Project Structure

### 5.1 Tech Stack
- **Language & Build:** Kotlin 2.x, Gradle Kotlin DSL + Version Catalog (`gradle/libs.versions.toml`).
- **SDK:** `minSdk = 32`, `compileSdk = 36`, `targetSdk = 36` (verified against local Android SDK in Phase 1A),
  `applicationId = "com.resomi.chareditor"`.
- **UI:** Jetpack Compose + Material 3.
- **Async & State:** Kotlin Coroutines, `StateFlow`, unidirectional MVVM (`UiState` + `Intent`/actions).
- **Serialization & Persistence:** `kotlinx.serialization` (JSON), Room (`version = 1`, `exportSchema = true`, all 5 entities),
  DataStore + `AndroidKeyStore` AES-256-GCM (prefs & encrypted PAT).
- **Networking & Auth:** **OkHttp** (GitHub REST, Git Data, Pull Requests, SHA-pinned Raw & Phase 4C ZIP APIs), Google Identity
  Services `AuthorizationClient` + Google Drive REST API v3.
- **DI:** Simple manual `AppContainer` (clean constructor injection, zero reflection/codegen overhead).
- **Formatting Gate:** `.editorconfig` (`max_line_length = 135`) enforced at build time via `ktlint` + markdown line-length check.

### 5.2 Package & Module Layout (Clean Single-Module Architecture)
- `domain/` is **strictly pure Kotlin (`0` `android.*` imports)** for sub-second JVM tests.

```text
app/src/main/kotlin/com/resomi/chareditor/
├── domain/
│   ├── model/         # Character, Glyph, Stroke, Pt, TagCategory, CharStatus (immutable, pure Kotlin)
│   ├── math/          # SplineMath (Thomas alg), TransformMath, HitTestMath, StrokeSimplifier
│   ├── codec/         # CharacterJsonCodec (strict v1 JSON compatibility)
│   └── history/       # UndoRedoHistory (unified immutable snapshot stack, cap 100)
├── data/
│   ├── local/         # Room DB (5 entities, exportSchema=true), PrefsDataStore, KeystoreCipher
│   ├── github/        # GitHubApiClient (2-step Trees + ETag, SHA Raw, Git Data PR API, Phase 4 ZIP)
│   ├── drive/         # DriveStageSyncClient (DRIVE_FILE stage/ sync, SHA-256 conflict, word.txt)
│   └── repository/    # CharacterRepository (local-first + GitHub SoT + Batch PR + Drive sync)
├── ui/
│   ├── editor/        # EditorViewModel, EditorScreen, CalligraphyCanvas, GestureArbiter,
│   │                  # MagnifierLoupe, DesktopKeys
│   ├── panels/        # PreviewStrip, TagPanel, StrokeListPanel, SimplifyBar, NudgePad
│   ├── browser/       # CharacterBrowserPanel, OpenCharDialog, ComponentImportDialog, PublishQueueDialog
│   ├── settings/      # SettingsDialog (GitHub PAT + Test button, Drive link, Guides, Underlay)
│   └── theme/         # Material 3 theme & typography
└── MainActivity.kt    # Resizable landscape-first entry + AppContainer wiring
```

---

## 6. Testing Strategy

1. **Pure-Kotlin Domain & Math Unit Tests (`app/src/test/...` — JVM, runs in seconds):**
   - `SplineMathTest`: Exact Thomas-algorithm parity with v1 fixtures (`app/src/test/resources/fixtures/`); `Locale.US` `#.##` &
     `-0 -> 0`; edge cases (`n = 0/1/2`, duplicate adjacent points, `0..511` bounds).
   - `CharacterJsonCodecTest`: Golden fixture round-trip (v1 `"二" 4E8C` + real `calligraphy` samples), `encodeDefaults = true`,
     `ignoreUnknownKeys = true`, legacy float `dots` tolerance, canonical key order & formatting diff check.
   - `StrokeSimplifierTest`: Adaptive RDP cap (`<= 50` pts on long cursive strokes), synchronous spline-error reduction within
     tolerance, post-Stage-1 corner protection (`>= 60°`), "Prune 1 safest point" selection & empty-removable-set boundary.
   - `TransformMathTest`: Rotation (`PI / 180.0`, reading original unmutated `x` before computing `y`), bbox-margin translate
     clamping (no border squish), zero-span bbox & min-scale guards, snapshot non-drifting transforms, and hit-testing.
   - `TagCategoryTest` & `UndoRedoHistoryTest`: Mutual exclusivity, backward-compatible parsing, 100-cap snapshot stack & branch clear.
2. **Repository & Sync Unit Tests (`app/src/test/...` — OkHttp `MockWebServer` + Coroutines Test):**
   - Room 5-entity persistence, offline auto-save/recovery, and `word.txt` parsing (BOM, comments, duplicates, BMP `4000..9FFF`).
   - Two-step GitHub Trees `ETag`/`304`, SHA-pinned raw fetch, and Phase 4C `ZipInputStream` path-traversal & size guards.
   - **Batch PR & Conflict Safety:** Idempotent `CREATING` recovery after `POST /pulls` timeout; branch cleanup on deterministic
     `403`; single-active-PR guard; `PR_OPEN -> DRAFT` on closed-unmerged; live Drive `sha256Checksum` verification before merge
     delete; offline `cleanupStatus = PENDING` retry; preserving post-PR re-edits as `DRAFT`; 2-choice Drive conflict prompt;
     non-resurrection of clean deleted drafts; `KeystoreCipher` bad-key recovery.
3. **UI Tests (`app/src/test/...` Robolectric + Compose UI; minimal `app/src/androidTest/...` emulator smoke):**
   - Fast JVM Robolectric Compose tests covering tool mode switching, focus-guarded Desktop keyboard shortcuts (`TextField`
     suppression), collapsible right panel (`< 600dp`), tag radio exclusivity, glyph chip delete guard, undo/redo enablement,
     mark-ready / PR contact sheet, and browser filtering.
   - Minimal `androidTest` smoke suite for real Android Tablet & Android Desktop emulator verification.

---

## 7. Phased Delivery Plan (CL-Sized Milestones)

Each sub-phase decomposes into small, single-intention CLs obeying Section 8.

### Phase 1 — Project Scaffold, Domain Engine & v1 Compatibility Suite
- **1A (Scaffold & Gates):** Android Gradle project (`libs.versions.toml`, Compose M3, `.editorconfig`, `ktlint` 135-char gate,
  placeholder icon, no Google Cloud config required).
- **1B (Core Models, Splines & Codec):** Pure-Kotlin immutable models, `SplineMath`, `CharacterJsonCodec`, verified against v1
  `arthurhsu/CharEditor` & `arthurhsu/calligraphy` golden fixtures (including exact stroke rendering constants).
- **1C (Math, Simplifier & History):** `TransformMath`, `HitTestMath`, `StrokeSimplifier` (adaptive RDP + corner protection + prune
  rank), `UndoRedoHistory`, and 100% passing `./gradlew testDebugUnitTest`.

### Phase 2 — Finger-First & Android Desktop Studio MVP (Local-First)
- **2A (Core Draw & Preview Loop):** Resizable Tablet/Desktop `EditorScreen` (with collapsible Right Panel), unified
  `CalligraphyCanvas` gesture arbiter (zoom/pan + guides), Draw mode with auto-simplify, Multi-Size Live Previews
  (`36dp`/`72dp`/`140dp`), Unified Undo/Redo, Room 5-table DB (`version = 1`), `OpenCharDialog`, and JSON import/export.
- **2B (Finger Fine-Tuning & Point Optimization):** Node Edit mode (touch Magnifier Loupe, relative drag, lift-jitter filter,
  tap-on-curve insert, touch Delete Node, Simplify slider + ghost overlay, Prune 1 safest point, micro-nudge D-pad).
- **2C (Transform, Desktop Ergonomics & Read-Only GitHub Validation):** Select/Transform handles + tap/Shift-tap select,
  categorized Tag picker, Glyph variant chips (`#0 楷`), focus-guarded Desktop mouse/keyboard shortcuts, **read-only GitHub raw
  character load** (zero PAT required, validating real `arthurhsu/calligraphy` editing early), plus ViewModel & Robolectric UI tests.

### Phase 3 — GitHub Sync, Batch PR Queue, `word.txt` Priority & Drive Stage Sync
- **3A (GitHub Index & `word.txt` Priority Queue):** Two-step Trees API (`ETag`), SHA-pinned raw fetch, `word.txt` parser + local
  SAF import, and `CharacterBrowserPanel` (Priority Queue, Drafts/Ready, GitHub index, local tag filter + coverage counter).
- **3B (Batch PR Queue & Contact Sheet):** Encrypted PAT (`DataStore` + `AndroidKeyStore` AES-256-GCM + backup exclusions + "Test
  PAT"), `Mark Ready`, single-active-PR guard, `PublishQueueDialog` (Visual Contact Sheet Grid + idempotent Git Data API batch
  commit + PR Markdown table + PR status reconciliation).
- **3C (Drive `stage/` Sync & Post-Merge Cleanup):** Copy needed v1 OAuth config (signing SHA-1 / OAuth client ID for
  `com.resomi.chareditor`), `AuthorizationClient` (`DRIVE_FILE`, `"In production"` GCP mode, persisted `stageFolderId`, SAF legacy
  import), SHA-256 conflict prompt, live-verified post-merge `stage/` cleanup + offline retry, and `MockWebServer` sync test suite.

### Phase 4 — Calligraphy Power Tools & Polish
- **4A:** **Stroke List & Order Panel** (highlight, ephemeral visibility toggle, drag reorder, stroke-order animation).
- **4B:** **Reference Underlay / Tracing Layer** (system font glyph & photo stored in `filesDir/underlays/` with opacity/scale/offset)
  + **Editing Power Tools** (lowest-error node highlight, Optimize All Strokes in Glyph, drag-lasso, numeric transform popover).
- **4C:** **Smarter Component / Radical Import** + optional commit-pinned **ZIP Full Local Index Sync** (`ZipInputStream`) +
  end-to-end QA on Android Tablet & Android Desktop emulators.

---

## 8. Repository & CL Workflow (`CharEditor2`)

All implementation work follows these strict rules:
- **Repository:** New GitHub repo `CharEditor2`, targeting the `master` branch.
- **CL Definition & Single Intention:** Each CL (change list: a focused local diff reviewed before committing and pushing to
  `master`) addresses exactly one cohesive intention.
- **CL Metadata Limits:** CL title `<= 80` characters; CL description `<= 100` words, wrapped at `<= 80` characters per line.
- **Review Gate (`egm-review-loop`):** Every CL must pass an iterative multi-persona Goldfish review loop (architecture,
  implementation readiness, simplicity, and comprehension checks) before requesting user review.
- **Push Gate:** Every CL requires explicit user **LGTM** before committing/pushing to remote GitHub.
- **Line Width:** All docs and source files stay `<= 135` characters per line.
