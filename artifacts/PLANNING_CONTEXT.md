# CharEditor v2 — Context & Planning Questionnaire

> **How to use this file:** Edit this file directly to check boxes (`[x]`) or fill in `>` / `Answer:` lines. Skip anything you don't have a strong opinion on (I will use the marked **(default)** recommendations). Once saved, just tell me to read it and we'll produce the architecture & implementation plan.

---

## 0. Quick Verification of What I Found in v1

Based on inspecting [`arthurhsu/CharEditor`](https://github.com/arthurhsu/CharEditor), here is my current understanding of v1. Please correct anything inaccurate below:

- **Core Purpose:** Vector Kanji/CJK calligraphy stroke & glyph editor feeding into [`arthurhsu/calligraphy`](https://github.com/arthurhsu/calligraphy).
  > Check the Goal & Motivation for v2 below for the overall picture.
- **Hierarchy & JSON Format (`512×512` coordinate space):**
  - `Character`: `{ "code": "4E8C", "text": "二", "glyphs": [...] }` (multiple glyph variants per character).
  - `Glyph`: `{ "tags": ["楷"], "strokes": [...] }` (8 tags: `楷`, `行`, `草`, `異`, `日`, `簡`, `優`, `改`).
    > 楷 行 草 這三個分別代表 楷書 行書 草書 等不同寫法
    > 異 日 簡 這三個分別代表 異體字 日文寫法 簡體字
    > 優 改 分別代表這個字的品質 優良 需改正
    > so there are three categories, each category can only have one tag. 
  - `Stroke`: `{ "dots": [x0, y0, ...], "splines": ["M ... C ...", ...] }` where cubic Bézier `splines` are interpolated from `dots` via a natural cubic spline (Thomas algorithm).
- **Storage & Workflow:**
  - Google Drive (`CharEditor/data/{4..9}/{CODE}.json`, `CharEditor/stage/{CODE}.json`, `CharEditor/word.txt`).
  - Falls back to fetching `https://raw.githubusercontent.com/arthurhsu/calligraphy/master/data/{digit}/{CODE}.json` when not found on Drive.
  - Saves always go to `stage/{CODE}.json`. Empty load input suggests a random unedited character from `word.txt`.

  > I use Google Drive to store the "raw" data points from what I draw using finger. I also use it to "resume" previous edit across devices.
  > The raw data contains too excessive points and not really smooth enough.
  > I then use the web interface to fine tune (i.e. ensure the shape and remove excessive points). The fine tuned results will be sent to github. Once the char is fine tuned and committed in github, it should be removed from Google Drive.
  > I do have a backup of github assets in my Google Drive, and they are not in sync with what's on GitHub
- **UI & Editing Model:**
  - Hardcoded `512dp` canvas + `100dp`/`200dp` previews + tag list + 3 rows of controls (looks tablet-oriented).
  - Renders by rebuilding an SVG string and parsing via `androidsvg` on every touch event.
  - 3 Scopes: `Char` (manage glyph variants), `Glyph` (select/move/rotate/zoom/delete strokes, tags, import glyph), `Stroke` (freehand draw or edit/add/delete control points).
- **Notable v1 Bugs / Technical Debt spotted:**
  - `Stroke.rotate()` uses `PI / 100.0` instead of `PI / 180.0` and reuses mutated `x` when computing `y`.
  - `DriveServiceHelper.listFilesInFolder()` doesn't paginate (Drive API caps at 100 items per page) and `MainViewModel.list()` only scans folders `4..9`.
    > This is by design. Since Drive files are for draft only, they should not exceed 100.
    > The folder structure is indexed by UTF code for a given char. All CJK chars are in the range of 4xxx to 9xxx. So 4-9 is enough.
  - `Glyph.clone()` shallow-copies strokes; `ActionQueue` undo/redo is split across 3 separate stacks and doesn't clear redo history on new edits.
  - Legacy `GoogleSignIn` API (`play-services-auth`) is deprecated; `SVGImageView` software-layer re-parsing causes lag during drawing.

**Any corrections to the above summary?**
> Answer: Corrections are in-line with > as start.
> I use vim as my default editor, please keep all future docs/source code no longer than 135 chars per line.
> Otherwise it's very painful for me to edit your doc.
> Ensure you keep the 512x512 coordinate space. I also did optimizations for coordinates so that the JSON file does not contain
  long decimals which has no visual effects.

---

## 1. Goals & Motivation for v2

**1.1 What are your top goals for building v2?** (check all that apply or add your own)
- [ ] Modernize UI/UX (Jetpack Compose, Material 3, smoother drawing & gestures)
- [ ] Fix v1 bugs, lag, and architectural debt
- [ ] Support new form factors (e.g., phone + tablet, or better tablet layout)
- [ ] Change or improve storage/sync (e.g., offline support, faster sync, GitHub integration)
- [ ] Add new editing features (list below)
- [X] Other:
> I'm a calligraphy master and want to preserve and share my skills.
> I don't like web apps, though I'm a master of creating them.
> I use an Android app (CharEdit) so that I can use my finger to draw the glyph.
> Current two versions of app (web and Android) make the whole flow tedious and I want to fix it.
> I have another web version in https://github.com/arthurhsu/calligraphy to fine tune the char strokes.

**1.2 What frustrated you most when actually using v1?**
> My workflow is what frustrated me the most. Here is the breakdown of the workflow:
> 1. I draw the character using my fingers. There are too many excessive points for each stroke, and I need to correct just some
     strokes to make the character looks better.
> 2. I load these characters into the desktop emulator version of the Android app so I can use mouse to fine tune it.
     I should have been able to do that using my fingers in the actual tablet but I can't.
     The fine tune process is also very time-consuming: I don't know what are the least points to keep so that the curve will
     look the same, therefore I need to keep try-error. The finger capture is also often not accurate when I draw, therefore
     I need to use mouse to fine tune it quite a bit and it's so time consuming.
> 3. Once everything is fine tuned, I then move the char JSONs manually from Google Drive to my local drive, and manually using
     git to move them to my github calligraphy assets repo
> 4. I then check the results using the web generator: https://arthurhsu.github.io/calligraphy, which can consume assets
> I want to combine step 1-2 so that they can be completed from within my tablet, and make step 3 less manual.

**1.3 Are there any v1 features you want to DROP in v2?**
> Answer: Feel free to drop anything that does not matter for my main goals. Let me know your plan before committing.

---

## 2. Target Devices, Screen & Input

**2.1 Primary target device(s):**
- [X] Android tablet (landscape / portrait? Model/size if specific: ________)
- [ ] Foldable
- [ ] Phone
- [X] ChromeOS / Android Desktop
- [ ] Responsive across both phone and tablet

**2.2 Primary input method:**
- [ ] Stylus (S-Pen / USI / Pixel Pen — do you want palm rejection / stylus-only draw mode / stylus button shortcuts?)
- [X] Finger touch
- [ ] Both stylus and finger (e.g., stylus draws, finger pans/selects)
- [ ] Mouse / trackpad / keyboard shortcuts

**2.3 Orientation preference:**
- [X] Landscape only
- [ ] Portrait only
- [ ] Adaptive (both orientations)

---

## 3. Data Model & Downstream Compatibility

**3.1 Must v2 remain 100% compatible with the v1 JSON schema (`code`, `text`, `glyphs[].tags`, `glyphs[].strokes[].dots`, `glyphs[].strokes[].splines`)?**
- [X] Yes — strict compatibility required (used directly by `arthurhsu/calligraphy` or other tools)
- [ ] Backward-compatible extensions allowed (e.g., optional new fields)
- [ ] No — open to redesigning the schema (explain downstream consumers if any):
> Notes: 

**3.2 Coordinate system & splines:**
- Keep `512 × 512` integer coordinate space and natural cubic Bézier interpolation?
  - [X] Yes, keep identical **(default)**
  - [ ] Change (specify: ________)
- Should `splines` continue to be precomputed and stored in the JSON (as opposed to only storing `dots`)?
  - [ ] Yes, downstream needs `splines` **(default)**
  - [ ] No, `dots` only is enough

**3.3 Character range & tags:**
- Beyond BMP `4xxx–9xxx` (e.g., CJK Ext A `3xxx`, Ext B+ `2xxxx` / surrogate pairs, Kana/punctuation)?
  - [ ] Yes, support any Unicode character / codepoint hex folder
  - [X] BMP CJK (`4xxx–9xxx`) only is fine
- Keep the exact 8 glyph tags (`楷`, `行`, `草`, `異`, `日`, `簡`, `優`, `改`)?
  - [X] Yes, keep as-is
  - [ ] Modify / allow custom tags (specify: ________)

**3.4 Any new stroke or glyph properties needed?** (e.g., variable stroke width / pressure sensitivity, stroke type/metadata, stroke order reordering, radical/component references)
> Answer: No 

---

## 4. Storage, Sync & Authentication

**4.1 How does your end-to-end workflow work today?** (e.g., how do files move from Drive `stage/` to `data/` or `arthurhsu/calligraphy` on GitHub?)
> Answer: 

**4.2 Preferred backend / storage strategy for v2:**
- [ ] Keep **Google Drive (`CharEditor/data`, `stage`, `word.txt`) + GitHub raw fallback** (fixing pagination & modernizing OAuth)
- [ ] **Local-first / Offline-capable** with background or manual sync to Google Drive
- [ ] **Direct GitHub integration** (e.g., read/write via GitHub API / PAT / PRs to `arthurhsu/calligraphy`)
- [ ] **Local storage / SAF** (pick a synced local folder, e.g. Syncthing/Drive desktop)
- [X] Other (Firebase, custom server, etc.): please refine your suggestion after reading the context I provided above. 

**4.3 App Identity & Google Cloud Setup:**
- Keep `applicationId = "com.resomi.chareditor"` (so it can reuse existing Google Cloud OAuth / `google-services.json`, or replace v1 on device)?
  - [X] Yes, reuse `com.resomi.chareditor`
  - [ ] No, use a new package/applicationId (e.g., `com.resomi.chareditor2`) so v1 and v2 can coexist on the same device
- Is `arthurhsu/calligraphy` still the upstream repo URL (`master` branch)?
  - [ ] Yes
  - [ ] Changed (new URL/branch: ________)

---

## 5. Canvas, Drawing & Editing UX

**5.1 Rendering engine:**
- Replace `SVGImageView` string-rebuilding with native **Jetpack Compose `Canvas`** rendering (keeping exact SVG path export for JSON)?
  - [ ] Yes **(recommended default — huge smoothness & responsiveness win)**
  - [X] Other preference: I don't mind that much about performance, but I want to ensure absolute data compatibility.

**5.2 Editing interactions — which upgrades do you want?** (check all that apply)
- [X] **Direct manipulation gestures** on selected strokes (drag to move, pinch/handles to scale X/Y or uniform, rotate handle) instead of (or alongside) numeric Rotate/Zoom dialogs
- [X] **Canvas zoom & pan** (zoom into canvas for fine control-point editing)
- [X] **Unified Undo / Redo** stack across all actions (instead of separate Char/Glyph/Stroke stacks)
- [X] **Insert / delete control points anywhere** along a stroke (not only append at end +30,+30)
- [X] **Stroke list / stroke order panel** (view stroke order, highlight, reorder, toggle visibility, animate stroke order)
- [X] **Reference underlay / tracing layer** (render system font character at low opacity or import a calligraphy photo underneath the grid to trace over)
- [X] **Configurable canvas guides** (toggle 米字格 / 九宮格 / concentric boxes / grid opacity)
- [X] **Smarter Import / Component reuse** (import strokes from another char/glyph even into a non-empty glyph, or pick specific strokes/radicals to copy)
- [X] **Better character browser / search / queue** (browse `stage`, `data`, `word.txt` progress stats, filter by tag, search by char/Unicode)
- [ ] **Configurable freehand sampling** (adjust point spacing / smoothing / simplification when drawing)
- [ ] **Keep the 3-scope mental model** (`Char` / `Glyph` / `Stroke`), or simplify into standard drawing tools (Draw / Select / Edit Points)?
  - [ ] Keep `Char` / `Glyph` / `Stroke` scopes
  - [X] Simplify into standard tool modes (Draw, Select/Transform, Node Edit)
  - [ ] Open to your recommendation

**5.3 Preview boxes:**
- v1 has a `100dp` and `200dp` live preview on the side. Still useful? Any changes (e.g., preview at multiple sizes, show all glyph variants side-by-side, dark/light ink)?
> Answer: I need preview on multiple sizes to ensure their look and feel are good.

---

## 6. Tech Stack, Quality & Scope

**6.1 Preferred Android stack:**
- [X] Modern standard **(default)**: Kotlin, Jetpack Compose + Material 3, Coroutines/Flow, ViewModel, `kotlinx.serialization`, Room (if offline cache), Gradle Version Catalog (`libs.versions.toml`)
- [ ] Anything specific you want included or avoided (e.g., Hilt vs manual DI, minSdk/targetSdk, etc.)?
  - `minSdk`: ___ (v1 was 32; default suggestion: `30` or `32`)
  - `targetSdk`: ___ (default: latest stable, e.g. `35`/`36`)
  - DI preference: [ ] Manual / simple DI container **(default for solo app)**  [ ] Hilt  [ ] Koin

**6.2 Development approach:**
- [X] Start with a clean MVP (core editor + local/Drive load & save + tests), then iterate on advanced features
- [ ] Build full feature set upfront
- [ ] Need local emulator / device testing during development? (Yes / No)

---

## 7. Anything Else?

Any extra context, links, screenshots, or ideas you want to share before we design v2:
> Notes: I also need better testing for this version
