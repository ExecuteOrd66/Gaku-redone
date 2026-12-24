# Offline dictionaries, local FSRS and review UI: design (draft v1)

Status: research and design only. Items marked **[UNVERIFIED]** need confirming against a primary source before they are relied on.
Research date: 2026-12-05.

## 0. Current state (this repo)
- `:core:dictionary`: `Dictionary` opens a prebuilt read-only SQLite (`tools/build_dict.py`: JMdict_e + KANJIDIC2 + Kanjium
  pitch). Tables: `entry(id, seq, rank, common)`, `form(entry_id, text, kana, idx, rank)`, `sense(... gloss ...)`,
  `reading_restr`, `pitch`, `kanji`, `meta`. About 63 MB, bundled in the APK. Glosses are English only.
- `UserDb` (`gaku_user.db`, v1, `onUpgrade` is a no-op): `user_word(text, reading, status, ts)`, `history`, and an
  `outbox` sync queue (target = `jiten` or `jpdb`, kind/action, lemma/reading/surface/sentence, meta, attempts/failed).
- `:core:srs`: `LocalParser`, `JitenParser`, `JpdbParser`. `ReviewService.mine/grade` writes the local status and then
  calls `queueAndFlush`, which pushes to Jiten (`srs/set-vocabulary-state`, review) or JPDB (deck add/remove, review).
- `:core:model`: `WordStatus` (UNKNOWN…MASTERED), `Grade` (NOTHING/SOMETHING/HARD/GOOD/EASY mapped to Jiten 1–4 and JPDB
  strings), `ParsedWord`, `Sense`.
- Gap: no local scheduler (due dates live only on the remote), no monolingual data, no user-imported dictionaries.

## 1. Findings

### 1.1 Jiten (reference "Jiten-like" feature set)
Sources: https://github.com/Sirush/Jiten, https://jiten.moe. Of the items below, the parser endpoint and `set-vocabulary-state` are
already used in `Parsers.kt` and `ReviewService.kt`. The rest comes from the site and README and was not checked in its source code.
- Word entries are JMdict-based and keyed by `(wordId, readingIndex)`. They have per-reading forms, POS, and English glosses (multilingual
  glosses from JMdict where available). Pitch accent is shown per reading.
- Each word has a frequency rank computed over Jiten's own media corpus (anime, VN, novels and so on), plus per-deck occurrence counts.
- Media decks give vocabulary lists per work and a coverage percentage: the share of a work's tokens that the user knows.
- Its known-state model is new / learning / known / mastered / blacklisted, with an FSRS-based SRS on the site **[UNVERIFIED which FSRS version]**.
  It can import known words from Anki or JPDB.
- Licence of the Jiten code and data: **[UNVERIFIED]**. Do not bundle Jiten's corpus frequency data unless the licence permits it.
  Gaku's local equivalent should be: JMdict entries + frequency rank + pitch + a known-state model + (later) per-text
  coverage computed on device from OCR history.

### 1.2 FSRS
- Org: https://github.com/open-spaced-repetition. Reference implementations: `fsrs-rs` (Rust, used by Anki; BSD-3-Clause),
  `py-fsrs` (MIT), `ts-fsrs` (MIT), and `go-fsrs`. Other ports exist, but no Kotlin or Java port is maintained by the org **[UNVERIFIED]**.
  Plan: write our own small Kotlin port, which the MIT and BSD licences allow, and test it against py-fsrs fixtures.
- **FSRS-6** (21 parameters w0..w20) is the newest version shipped widely (Anki 25.x, py-fsrs 6.x). Default parameters
  (py-fsrs, **[VERIFY against the current release]**):
  `0.212, 1.2931, 2.3065, 8.2956, 6.4133, 0.8334, 3.0194, 0.001, 1.8722, 0.1666, 0.796, 1.4835, 0.0614, 0.2629, 1.6483, 0.6014, 1.8729, 0.5425, 0.0912, 0.0658, 0.1542`.
  Core formulas (G = 1 Again, 2 Hard, 3 Good, 4 Easy; t = elapsed days):
  - Forgetting curve: `R(t,S) = (1 + F·t/S)^(-w20)` with `F = 0.9^(-1/w20) - 1`. Interval for retention r: `I = S/F·(r^(-1/w20) - 1)`.
  - Initial values: `S0(G) = w[G-1]`; `D0(G) = w4 - e^(w5·(G-1)) + 1`, clamped to [1,10].
  - Difficulty update: `ΔD = -w6·(G-3)`; `D' = D + ΔD·(10-D)/9`; mean reversion `D'' = w7·D0(4) + (1-w7)·D'`.
  - Stability after a successful recall: `S' = S·(e^w8·(11-D)·S^(-w9)·(e^(w10·(1-R))-1)·hard·easy + 1)`, where hard = w15 if G=2 and easy = w16 if G=4.
  - Stability after a lapse: `S' = min(S, w11·D^(-w12)·((S+1)^w13-1)·e^(w14·(1-R)))`.
  - Same-day (short-term) reviews: `S' = S·e^(w17·(G-3+w18))·S^(-w19)`. This factor is kept ≥ 1 when G ≥ 3.
- **FSRS-7**: there are signs it exists, but its status is unclear. The Haskell package `haskell-fsrs` describes "FSRS-7" with 34 parameters and
  says the reference is fsrs-rs with `PARAM_LEN = 34` (https://hackage-content.haskell.org/package/haskell-fsrs). An arXiv paper
  (https://arxiv.org/pdf/2610.10548) describes a short-term stability as a third state variable. srs-benchmark lists FSRS-7 as
  supporting fractional intervals (https://github.com/open-spaced-repetition/srs-benchmark). The KanKey store listing claims
  to use FSRS-7. However, Anki forum threads (https://forums.ankiweb.net/t/when-will-anki-integrate-fsrs-7/69997) say it has not
  yet been merged or released into Anki. **[UNVERIFIED: final formulas and default weights of FSRS-7.]**
- Recommendation: ship FSRS-6 now behind a version-pluggable interface. Add FSRS-7 as a second implementation when
  fsrs-rs or py-fsrs publish a tagged release with its defaults.
  ```kotlin
  interface Scheduler { val version: String; val paramCount: Int
      fun next(card: CardState, rating: Rating, now: Instant): CardState   // pure
      fun retrievability(card: CardState, now: Instant): Double }
  data class CardState(val stability: Double?, val difficulty: Double?, val extra: DoubleArray, // FSRS-7 3rd var
      val phase: Phase, val step: Int, val due: Instant, val lastReview: Instant?, val reps: Int, val lapses: Int)
  object Schedulers { fun create(version: String, params: DoubleArray, retention: Double): Scheduler }
  ```
  Store `scheduler_version` and `params` (JSON) with each preset. Store the full review log so parameters can be re-optimised
  or migrated later; the optimiser is out of scope for v1, which uses the defaults.

### 1.3 KanKey
- Source: Google Play `app.kankey` ("KanKey: Read & Write Kanji", https://play.google.com/store/apps/details?id=app.kankey).
  These claims come from the developer's own listing, and no independent review was found:
  kanji reading in sentences plus handwriting with stroke grading, over 50k questions across 12 levels modelled on the Kanken,
  a timed mock exam, FSRS-7 scheduling (in the "Plus" tier), offline use with no account, no ads, and sync, profiles and dark theme in Plus.
- **[UNVERIFIED: exact card layout and button set; the app was not inspected.]** The design below borrows only the
  general ideas: questions shown in a sentence context, active production instead of only recognising, offline-first, and FSRS. Use no
  KanKey names, wording, colours or assets.

### 1.4 Monolingual and frequency data (licences)
| Source | Content | Licence | Use |
|---|---|---|---|
| JMdict / KANJIDIC2 (EDRDG) | J→E (plus other languages) | CC BY-SA 4.0 | already bundled |
| Kanjium (pitch) | pitch accents | CC BY-SA 4.0 **[VERIFY]** | already bundled |
| Japanese Wiktionary via kaikki.org / wiktextract (https://kaikki.org/dictionary/rawdata.html) | J→J definitions, some examples | CC BY-SA 4.0 + GFDL | **only redistributable JP-JP source**; offer as an optional download |
| Tatoeba (https://tatoeba.org/en/downloads) | JP sentences (+EN) | CC BY 2.0 FR (some CC0) | optional example-sentence pack |
| Commercial JP-JP dictionaries (大辞林, 明鏡, 新明解, 三省堂 etc. as Yomitan zips) | J→J | proprietary | **user import only, never bundled or downloaded by Gaku** |
| JPDB frequency (Yomitan zip by Kuuuube et al.) | freq rank | **[UNVERIFIED / unclear]** | user import |
| BCCWJ frequency list (NINJAL) | corpus freq | NINJAL terms, research use **[VERIFY before redistributing]** | user import |
| Innocent Corpus frequency (VN/novels) | freq | **[UNVERIFIED]** | user import |
| Jitendex (https://jitendex.org) | J→E, JMdict-derived | CC BY-SA 4.0 | optional download (better EN formatting) |

Yomitan dictionary format (https://github.com/yomidevs/yomitan, `ext/data/schemas/`): a zip containing `index.json`
(`title`, `revision`, `format` 3, optional `author`, `attribution`, `sourceLanguage`/`targetLanguage`, `frequencyMode`) plus:
- `term_bank_N.json`: rows `[expression, reading, definitionTags, rules, score, glossary[], sequence, termTags]`.
  Glossary items are a string, `{type:"text"}`, `{type:"structured-content", content}` (an HTML-like tree), or `{type:"image"}`.
- `term_meta_bank_N.json`: `[expression, "freq"|"pitch"|"ipa", data]`. Freq data is a number, `{value, displayValue}`, or `{reading, frequency}`.
  Pitch data is `{reading, pitches:[{position, nasal?, devoice?}]}`.
- `kanji_bank_N.json` / `kanji_meta_bank_N.json` / `tag_bank_N.json`, plus image files.

## 2. Design

### 2.1 Data model
**A. Bundled `dict.db` (read-only, unchanged schema).** Add `form.freq INTEGER` (corpus rank, NULL if unknown), filled by
`build_dict.py` only from a freq source with a compatible licence. Otherwise keep JMdict `rank`.

**B. New `gaku_dicts.db` (writable, owned by `:core:dictionary`).** It holds every imported or downloaded dictionary, so the
bundled DB stays immutable:
```sql
CREATE TABLE dict(id INTEGER PRIMARY KEY, title TEXT UNIQUE, revision TEXT, kind TEXT,  -- 'term'|'freq'|'pitch'|'kanji'
  lang_src TEXT, lang_dst TEXT,          -- 'ja','ja' => monolingual
  priority INTEGER, enabled INTEGER, attribution TEXT, source TEXT, imported_at INTEGER, term_count INTEGER);
CREATE TABLE term(dict_id INTEGER, expr TEXT, reading TEXT, def_tags TEXT, rules TEXT, score INTEGER,
  glossary BLOB,                         -- JSON (structured-content kept verbatim, rendered in UI)
  seq INTEGER, term_tags TEXT);
CREATE INDEX term_expr ON term(expr); CREATE INDEX term_reading ON term(reading);
CREATE TABLE term_meta(dict_id INTEGER, expr TEXT, reading TEXT, mode TEXT, value REAL, display TEXT, data TEXT);
CREATE INDEX term_meta_expr ON term_meta(expr, mode);
CREATE TABLE kanji_def(dict_id INTEGER, ch TEXT, onyomi TEXT, kunyomi TEXT, tags TEXT, meanings TEXT, stats TEXT);
CREATE TABLE tag(dict_id INTEGER, name TEXT, category TEXT, ord INTEGER, notes TEXT, score INTEGER);
CREATE TABLE media(dict_id INTEGER, path TEXT, bytes BLOB);
```
Delete a dictionary with `DELETE ... WHERE dict_id=?` and then `VACUUM` (run in the background).

**C. `gaku_user.db` v2.** Implement `onUpgrade` 1→2. The new tables are owned by `:core:fsrs`'s Android-side store, which lives in `:core:srs`:
```sql
CREATE TABLE card(id INTEGER PRIMARY KEY AUTOINCREMENT, lemma TEXT, reading TEXT, kind TEXT DEFAULT 'vocab', -- 'vocab'|'kanji'
  dict_entry_id INTEGER, sentence TEXT, source TEXT,                      -- OCR context sentence + app/window
  phase INTEGER, step INTEGER, stability REAL, difficulty REAL, extra TEXT,  -- extra = JSON for FSRS-7 state
  due INTEGER, last_review INTEGER, reps INTEGER, lapses INTEGER, suspended INTEGER DEFAULT 0,
  preset_id INTEGER DEFAULT 1, created INTEGER, UNIQUE(lemma, reading, kind));
CREATE INDEX card_due ON card(suspended, due);
CREATE TABLE review_log(id INTEGER PRIMARY KEY AUTOINCREMENT, card_id INTEGER, ts INTEGER, rating INTEGER,
  elapsed_ms INTEGER, duration_ms INTEGER, s_before REAL, d_before REAL, s_after REAL, d_after REAL,
  scheduler TEXT, synced_outbox_id INTEGER);
CREATE TABLE fsrs_preset(id INTEGER PRIMARY KEY, name TEXT, version TEXT, params TEXT, retention REAL,
  learning_steps TEXT, relearning_steps TEXT, max_interval_days INTEGER, new_per_day INTEGER, fuzz INTEGER);
```
`user_word.status` becomes a projection of the card's state. LEARNING means a card in phase learning or review with S < 21d,
KNOWN means S ≥ 21d, MATURE means S ≥ 90d, and DUE means due ≤ now. MASTERED and DISMISSED stay manual (the user's never-forget and blacklist
actions). Write the projection in the same transaction as the card update, so the overlay keeps reading only `user_word`.

### 2.2 Modules
- **New `:core:fsrs`**: pure Kotlin/JVM (`kotlin("jvm")`), with no Android dependencies. It contains `Rating`, `CardState`, `Phase`, `Scheduler`,
  `Fsrs6Scheduler`, `Schedulers`, `Fuzz` (a seeded fuzz range like py-fsrs), and `LearningSteps`. A JUnit test compares results with
  py-fsrs outputs. (The plan says "no unit tests", but this module needs golden tests anyway because it is pure and cheap to test.)
- `:core:dictionary`: `DictStore` (`gaku_dicts.db`), `YomitanImporter` (streams the zip with `ZipInputStream` + `JsonReader`,
  imports in batched transactions, reports progress, can be cancelled), `StructuredContent` → plain or spanned text model,
  and `DictionaryRegistry`, which merges lookups across the bundled db and enabled imported dicts in priority order and provides a
  monolingual-first mode.
- `:core:model`: add `Definition(dictTitle, glosses or structured, lang)` and `ParsedWord.freqRank`, `ParsedWord.definitions`.
  Keep `senses` for backwards compatibility.
- `:core:srs`: `LocalSrsRepository` (cards, logs, presets in `UserDb`) and `ReviewSession` (queue building, undo).
  `ReviewService.grade` routes through the local scheduler first and then to the outbox.
- `:app`: `OnboardingActivity` (dictionary step), `DictionariesActivity` (import, order, enable), `ReviewActivity`, and
  `DownloadWorker` (WorkManager, resumable, checks SHA-256).

### 2.3 First-run onboarding (offline-first)
1. Welcome and permissions (existing flow).
2. **Definitions language**: *English (bilingual, bundled and ready offline)*, *Japanese (monolingual)*, or *Both: Japanese first, English
   fallback*. Choosing Japanese offers: (a) download the "Wiktionary JA" pack (built by `tools/build_wiktionary.py` from
   kaikki.org ja-extract, CC BY-SA). The estimated size is 15–40 MB compressed **[UNVERIFIED]**, hosted on GitHub Releases. (b) "Import Yomitan zip…" through
   SAF `ACTION_OPEN_DOCUMENT`, for a dictionary the user already owns. Show a licence note: "Gaku does not provide commercial dictionaries".
3. **Frequency source**: bundled JMdict priority (default), or import a Yomitan freq zip (JPDB, BCCWJ, Innocent).
4. **Review mode**: *Local (FSRS, offline)*, *Jiten*, *JPDB*, or *Local + sync to Jiten/JPDB*. Desired retention defaults to 0.90,
   and new cards per day to 20.
5. Optional packs: Tatoeba example sentences (~5–10 MB **[UNVERIFIED]**) and Jitendex.
Bundled: `dict.db` (JMdict/KANJIDIC2/pitch, 63 MB) and the OCR models. Everything else is optional. Every step can be skipped and
changed later in Settings. Downloads run only on Wi-Fi by default, and the app stays fully usable before they finish.

### 2.4 Review screen UX (original design; the general ideas are inspired by KanKey/JPDB)
- Queue order: due reviews (oldest first, interleaved with relearning), then new cards up to the daily limit. A header shows counts
  (new / learning / due) and a progress bar.
- **Front**: the target word, large, inside the original OCR sentence (with the target highlighted), plus a small source chip (the app name and
  date). Mode toggle: *recognise* (word → meaning) or *read* (kanji → type or say the reading. A typed answer is checked against the readings,
  and a correct reading pre-selects Good).
- **Back**: reading with furigana, the pitch graph (reuse `PitchView`), definitions (monolingual first if that mode is set, with an EN expander),
  a kanji breakdown, frequency, and a sentence audio/TTS button.
- **Grade buttons**: Again / Hard / Good / Easy, each showing its next interval ("10m", "3d", "2w", computed by calling `Scheduler.next` for all four ratings).
  Map Again to `Grade.NOTHING`, Hard to HARD, Good to GOOD and Easy to EASY. Keep "Something" as an optional fifth button for JPDB parity, with a local rating
  of Again. Gestures: swipe left = Again, right = Good. Keyboard 1–4. Undo for the last card.
- Card actions: suspend, never forget, blacklist, edit sentence, open in Jiten. End-of-session summary: reviews, retention %,
  and a forecast for tomorrow.
- Overlay integration: the grading buttons in `WordDetailWindow` call the same `ReviewSession.gradeOutOfQueue`.

### 2.5 Local FSRS and the remote outbox
- **Source of truth by mode.** In *Local* mode the local `card` table is authoritative and nothing is enqueued. In *Jiten/JPDB* mode
  (current behaviour) the remote schedules, and the local state only mirrors status. In *Local + sync*, the local scheduler is authoritative for
  due dates, and each local review also enqueues an outbox row `kind="review"` with `meta.rating` and `meta.review_log_id`, so
  the remote reflects the review (Jiten keeps its own FSRS; the two schedules can drift, which is accepted and documented).
- Outbox rows stay idempotent per `review_log_id`. `review_log.synced_outbox_id` links each review to its outbox row. A local
  review never blocks on the network. The existing `flush()` and `SyncWorker` stay unchanged.
- Import from the remote: a "pull known words" action (Jiten vocabulary state or JPDB deck) creates cards with
  `phase=review` and S seeded from status (KNOWN = 30d, MATURE = 120d, MASTERED gets the never-forget flag). **[UNVERIFIED: the Jiten
  endpoint that exports user vocab state.]**

## 3. Work packages (parallel; file ownership is exclusive)
**WP1: `:core:fsrs` scheduler (pure JVM).** Owns `core/fsrs/**` and adds a single `include(":core:fsrs")` line in
`settings.gradle.kts`. Delivers the `Scheduler` API, `Fsrs6Scheduler`, learning steps, fuzz, interval preview, and golden tests against py-fsrs.
It depends on nothing, so it goes first and has no blockers. The API shape in 1.2 is the contract.

**WP2: imported dictionaries and monolingual lookup.** Owns `core/dictionary/src/main/kotlin/app/gaku/dictionary/{DictStore,
YomitanImporter,StructuredContent,DictionaryRegistry}.kt` (new files), the additive `Definition`/`freqRank` changes in `core/model/.../Words.kt`,
and `tools/build_wiktionary.py`, plus the `form.freq` column in `tools/build_dict.py`. It must not touch `UserDb.kt`.

**WP3: local SRS persistence and sync glue.** Owns `core/dictionary/.../UserDb.kt` (v2 migration, card, review_log and preset tables),
`core/srs/.../LocalSrsRepository.kt`, `ReviewSession.kt` (new), and the edits to `ReviewService.kt` (grade routing and the outbox
`review_log_id`). Adds a `:core:srs` dependency on `:core:fsrs` and codes against the WP1 interface (stub it until WP1 lands).

**WP4: app UI (onboarding, dictionaries, review).** Owns `app/src/main/kotlin/app/gaku/ui/{OnboardingActivity,
DictionariesActivity,ReviewActivity}.kt` (new), `DownloadWorker.kt`, the new keys in `Settings.kt`/`SettingsActivity.kt`, the
manifest entries, and the use of `ReviewSession` in `overlay/WordDetailView.kt`. It builds against the WP2 and WP3 interfaces from
2.2 and merges last.

Merge order: WP1 → (WP2 ∥ WP3) → WP4. The only shared file is `Words.kt`, owned by WP2, and its changes are additive only.
