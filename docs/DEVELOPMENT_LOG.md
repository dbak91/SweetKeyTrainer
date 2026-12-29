# DABBOARD — Development Log & Architectural Decisions

## Entry 001 — Phase 1 Research, Licence Audit & Foundation Selection (2026-12-27)
- **Evaluated Repositories:** `Ahmad-A0/pboard` (MIT code / CC BY-SA 4.0 LMs), `marx161-cmd/SpectreBoard` (GPL-3.0), `AnySoftKeyboard/AnySoftKeyboard` (Apache-2.0), `florisboard/florisboard` (Apache-2.0), `florisboard/nlp` (Apache-2.0, C++ alpha, no native Windows support), `CrnchyBekfast/AutoBoard` (GPL-3.0, 762 MB Gemma 3 1B + screen-scraping `AccessibilityService`), and `CastrixAI/Castrix-lingua-1.0` / `CastrixLTD/scriba` (Apache-2.0 code / CC BY-SA 4.0 `.slm` weights).
- **ADR-01 (Clean Multi-Module Kotlin `:engine` + `:app`):**
  - Adopted a pure-Kotlin modular split (`:engine` pure JVM + `:app` native Android `InputMethodService` with hardware-accelerated `Canvas` `KeyboardView`) under permissive Apache-2.0 licensing, avoiding GPL-3.0 copyleft taint (`HeliBoard`/`SpectreBoard`/`AutoBoard`) and avoiding `AccessibilityService` screen scraping (`AutoBoard`).

## Entry 002 — Phase 2 Native Android IME & 32,480-Word British English (`en-GB`) Lexicon (2026-12-27)
- Built `tools/build_british_nlp_assets.py` combining Public Domain British English Gutenberg classics (Doyle, Austen, Wells) with open permissive English frequency lists and 212 UK-preferred / 170 US-variant explicit orthography pairs (`colour/color`, `favourite/favorite`, `organise/organize`, `centre/center`, `theatre/theater`, `travelling/traveling`, `Yorkshire`, `puddings`, `aubergine`, `courgette`, `Wi-Fi`, `air-frying`).
- Implemented `BritishLexicon.kt` with 26-bit character bitmask popcount pruning + bounded Damerau-Levenshtein retrieval (`< 1.5 ms` across 32,480 words) and compositional hyphenated compound validation (`isLegitimateHyphenatedOrCompound`) so intentional hyphens (`air-frying`) are never stripped into `airdrying`.
- Implemented `DabBoardService.kt` (`InputMethodService`), `DabKeyboardView.kt` (`Canvas` 5-page keyboard: UK QWERTY, Symbols 1, Symbols 2, Number Pad, Offline Emoji & RAM-only Clipboard), and `SuggestionStripView.kt`.

## Entry 003 — Phase 3 Individual Physical Touch Calibration & 7-Stage Training Wizard (2026-12-27)
- Implemented `PersonalSpatialCalibrator.kt` with full $2\times 2$ anisotropic covariance matrices updated online via Normal-Inverse-Wishart (NIW) Bayesian conjugate posteriors in pitch-normalized key coordinates `u = (x - cx)/pitchW, v = (y - cy)/pitchH`.
- Stratified spatial models by `PostureProfile` (`Orientation` × `HandMode`), added hierarchical left-thumb / right-thumb zone priors, dual Long-Term ($\gamma = 0.998$) and Short-Term ($\gamma = 0.93$) Welford trackers, confidence gating, and $2\times 2$ eigenvalue clamping.
- Verified affine resize invariance: resizing keyboard dimensions (`85%` width, `780px` height) retained `90.6%` single-key spatial hit accuracy (up from `48.4%` pre-calibration on shifted diagonal thumb taps).
- Built 1,149 structured progressive prompts across Stages A–G (`en_gb_training_prompts.tsv`), `TrainingEngine.kt`, `TrainingWizardActivity.kt`, and `CalibrationInspectorActivity.kt` (interactive $2\sigma$ covariance heatmap + selective per-key reset).

## Entry 004 — Phase 4 Explicit 6-State Correction State Machine & Continuous Personal Learning (2026-12-27)
- Implemented `CorrectionStateMachine.kt` explicitly tracking `AUTOMATICALLY_CORRECTED`, `SUGGESTED_BUT_UNACCEPTED`, `USER_SELECTED_SUGGESTION`, `MANUALLY_EDITED`, `REVERTED_AUTOMATIC_CORRECTION`, and `DELIBERATELY_RETAINED_UNUSUAL`.
- Implemented both immediate Backspace/Undo-chip reversion and deferred cursor-back manual edit detection (`onManualWordEditedInBuffer`), recording persistent `RejectedCorrectionRule` vetoes (`air-frying -> airdrying = REJECTED`) and in-session span locks.
- Verified 0.0% rejected-correction recurrence across simulated session restarts on `"I am going to be air-frying some yorkshire puddings"`.

## Entry 005 — Phase 5 Hybrid On-Device Contextual NLP Integration (2026-12-27)
- Trained a 1,536-vocab ($D=48, H=64$) word-level GRU Contextual Neural Language Model via mini-batch BPTT + Adam (held-out validation Perplexity dropped from `1538.3` to `31.6`, `8/8` neighbour disambiguation checks passed) and exported int8 row-quantised binary weights (`en_gb_gru_int8.dbnn`, `221.8 KB`), paired with a 50,000-entry Stupid-Backoff Trigram/Bigram model (`en_gb_trigram.dblm`).
- Integrated two-tier synchronous + background generation-guarded rescoring in `DabBoardService.kt` (`"Space is final"`).

## Entry 006 — Phase 6 Benchmarking, Privacy Audit & Signed Release APK Delivery (2026-12-27)
- Automated manifest audit (`ManifestPrivacyAndImeAuditTest`) verifies zero `INTERNET`, `ACCESSIBILITY`, `READ_CONTACTS`, or `RECORD_AUDIO` permissions and `allowBackup="false"`.
- Full 4-tier benchmark (`TypingBenchmarkHarness`) demonstrated WER reduction from `51.5%` (uncalibrated static hitbox baseline) -> `20.1%` (DabBoard cold start) -> `4.1%` (post-quick calibration) -> `3.0%` (full calibration + personal learning), with `0.0%` spoilage, `0%` rejected-correction recurrence, and `0.51 ms` P50 / `1.76 ms` P95 suggestion latency.
