# DABBOARD — Phase 6: Benchmarks, Calibration Plots, Privacy Audit & APK Verification

> Historical 1.0 report. See [TRAINING_AND_LEARNING.md](TRAINING_AND_LEARNING.md) for the current design and figures.

> [!NOTE]
> All measurements below were generated from automated runs of [`DabBoardEngineTest.kt`](../engine/src/test/kotlin/uk/co/dbak91/dabboard/engine/DabBoardEngineTest.kt), [`TypingBenchmarkHarness.kt`](../engine/src/main/kotlin/uk/co/dbak91/dabboard/engine/benchmark/TypingBenchmarkHarness.kt), [`ManifestPrivacyAndImeAuditTest.kt`](../app/src/test/java/uk/co/dbak91/dabboard/ManifestPrivacyAndImeAuditTest.kt), and Android SDK binary inspection (`aapt2` + `apksigner`). The exact same benchmark harness is embedded inside the Android app (**Section 5 of `MainActivity`**) so you can re-run hardware benchmarks directly on your **Google Pixel 8a** at any time.

---

## 1. Head-to-Head Measurable Benchmark Results

Identical recorded physical touch sequences (simulating a realistic two-thumb Pixel 8a typist whose left thumb lands $+0.36$ key-widths right / $+0.14$ down at a $+24^\circ$ diagonal approach angle, and whose right thumb lands $-0.33$ left / $+0.16$ down at $-26^\circ$, evaluated across British English prose, neighbour-key minimal pairs, technical terms, and `"I am going to be air-frying some yorkshire puddings"`) were replayed across four configurations:

![DABBOARD Benchmark Comparison](dabboard_benchmark_comparison.png)

| System Configuration | Word Error Rate (WER ↓) | Character Error Rate (CER ↓) | Physical Key Hit Accuracy (↑) | Top-1 Word Accuracy (↑) | Top-3 Suggestion Accuracy (↑) | False Autocorrect / Spoilage (↓) | Rejected-Correction Recurrence (↓) | Est. Backspaces / 100 Words (↓) | P50 Decode Latency | P95 Decode Latency |
| :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| **1. Static Uncalibrated Baseline** *(Fixed hitboxes + US/hyphen-stripping autocorrect, no rejection lock)* | **51.5%** | **19.9%** | 82.1% | 48.5% | 69.8% | **29.5%** | **100.0%** | 323.1 | 0.28 ms | 1.06 ms |
| **2. DABBOARD — Cold Start** *(0 touches learned; 32.5k `en-GB` lexicon + Trigram + Int8 GRU + Compound Guard)* | **20.1%** | **8.9%** | 82.2% | 79.9% | 92.9% | **0.0%** | **0.0%** | 118.9 | 0.74 ms | 1.39 ms |
| **3. DABBOARD — Post-Quick Calibration** *(~2 min guided session, NIW $2\times 2$ covariance active)* | **4.1%** | **1.0%** | **93.3%** | **95.9%** | **99.4%** | **0.0%** | **0.0%** | 24.3 | 0.74 ms | 1.67 ms |
| **4. DABBOARD — Full Calibration + Continuous Personal Learning** | **3.0%** | **0.5%** | **94.1%** | **97.0%** | **99.4%** | **0.0%** | **0.0%** | **16.6** | **0.51 ms** | **1.76 ms** |

---

## 2. Dedicated Spatial Calibration Benchmark & Learned $2\sigma$ Distributions

- **Boundary-Crossing Shifted Thumb Test (`±0.44` key-width horizontal shift + diagonal skew):**
  - Raw uncalibrated geometric key hit accuracy: **48.4%**
  - Post-calibration NIW $2\times 2$ anisotropic posterior accuracy: **90.6%** (**+42.2 percentage point improvement**)
- **Dynamic Layout Resize Invariance Test:**
  - After resizing the keyboard from `100%` width × `640px` height to `85%` width × `780px` height (simulating height/width adjustment or One-Handed docking), pitch-normalized transformation retained **90.6%** single-key hit accuracy with **zero loss of learned spatial data**.

![Learned Per-Key 2-Sigma Spatial Calibration Distributions](calibration_learned_distributions.png)

Notice how the left-hand keys (`Q, W, E, R, T, A, S, D, F, G, Z, X, C, V`) exhibit amber mean-shift vectors pointing down-right with positive diagonal tilt, whereas the right-hand keys (`Y, U, I, O, P, H, J, K, L, N, M`) shift down-left with opposite diagonal tilt — matching the physical arc of human two-thumb typing.

---

## 3. Critical Acceptance & Regression Test Results

| Acceptance / Regression Scenario | Expected Behaviour | Verified Automated Test Result |
| :--- | :--- | :--- |
| **`"I am going to be air-frying some yorkshire puddings"`** | Never strip hyphen into `"airdrying"`; if `"airdrying"` ever occurred and user manually restored `"air-frying"`, record `air-frying → airdrying = REJECTED`, persist across restart, and **0%** recurrence thereafter. | **PASSED** (`0.0%` recurrence across 5 post-restart trials) |
| **British English Orthography (`en-GB` Default)** | Keep `colour`, `favourite`, `organise`, `realise`, `centre`, `theatre`, `travelling`, `cancelled`, `Yorkshire`, `aubergine`, `courgette` untouched; fix typos `coloyr` → `colour`, `favourute` → `favourite` (never US `color`/`favorite`). | **PASSED** (`12/12` UK orthography assertions) |
| **Technical, Proper & Compound Vocabulary** | Preserve `Wi-Fi`, `air fryer`, `Yorkshire puddings`, `software development`, `Android applications`, `Edinburgh`, `Worcestershire`, `Bayesian`, `covariance`, `microservices`, `Kotlin`, `on-device`, `self-learning`. | **PASSED** (`0.0%` false spoilage) |
| **On-Device Int8 GRU Contextual Disambiguation** | `en_gb_gru_int8.dbnn` (`221.8 KB`, trained PPL `1538.3 → 31.6`) disambiguates `there/three`, `form/from`, `quiet/quite`, `air-frying → yorkshire → puddings` in `< 0.5 ms`. | **PASSED** (`8/8` contextual checks) |
| **Password / PIN / Incognito / Paused-Learning Privacy Guard** | Zero vocabulary, bigram, spatial, or clipboard writes when `TYPE_*_PASSWORD`, `IME_FLAG_NO_PERSONALIZED_LEARNING`, `incognitoMode`, or `learningPaused` is active. | **PASSED** (`0` leaked records) |

---

## 4. Binary APK Privacy, Permissions & Cryptographic Signature Audit

Inspected directly against the compiled release binary (`DABBOARD-v1.0.0-uk-release.apk`, **2.14 MB**) using Android Build-Tools `36.0.0`:

```text
$ aapt2.exe dump permissions DABBOARD-v1.0.0-uk-release.apk
package: uk.co.dbak91.dabboard
uses-permission: name='android.permission.VIBRATE'
```

- **`android.permission.INTERNET`:** **ABSENT** (100% physically incapable of opening network sockets).
- **`android.permission.BIND_ACCESSIBILITY_SERVICE`:** **ABSENT** (unlike AutoBoard, DABBOARD never scrapes other apps' windows).
- **`android:allowBackup="false"` & `android:fullBackupContent="false"`:** **ENFORCED** (personal typing profiles are never uploaded to cloud backups).
- **`apksigner verify --verbose`:** **VERIFIED (`APK Signature Scheme v2: true`, 2048-bit RSA, `CN=DABBOARD UK, O=dbak91, L=Yorkshire, C=GB`)**.
