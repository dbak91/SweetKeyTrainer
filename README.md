<img src="docs/logo.png" width="96" alt="SweetKey Trainer dB logo">

# SweetKey Trainer

**The Android keyboard that learns where your thumbs actually land.**

- **Website:** [dbak91.co.uk/projects/sweetkeytrainer.html](https://dbak91.co.uk/projects/sweetkeytrainer.html)
- **Download:** [Latest signed APK](https://github.com/dbak91/SweetKeyTrainer/releases/latest)

Every thumb misses keys in its own way. SweetKey Trainer maps your personal sweet spot on each key and quietly aims for that spot instead of the middle of the printed letter. Type for a minute, stop whenever you like, and it keeps getting better from your everyday messages.

<p>
<img src="docs/sweet-spots.png" width="300" alt="Map showing a shaped touch area for each letter with sweet spots and scattered taps">
<img src="docs/screenshots/training.png" width="292" alt="Training a short phrase on the full SweetKey Trainer keyboard">
</p>

## Train once, keep improving

- **A sweet spot for every key.** Each key learns the centre, spread and tilt of your taps. Neighbouring keys lean on each other, so gains spread across the board early on.
- **Flexible key areas.** Each letter gets its own shaped touch area. If you keep catching F when you mean G, G's area stretches towards F.
- **Stop-any-time training.** Type short phrases on the same keyboard you use every day, focused on the keys that need it most. Leave mid-word and your progress is saved for next time. Quick, full, daily and free-typing sessions are there too.
- **Everyday learning.** Words you keep, suggestions you choose, keys you retype and mistakes you go back and fix later all refine your sweet spots. Learning happens when you close the keyboard, so typing stays quick and passing typos don't count.
- **Every button learns.** As you type day to day, Shift, Backspace, Space, punctuation and Enter learn their own sweet spots too. If you catch Shift instead of A and type "Nd", it can put "and" back.
- **See your own map.** The **My sweet spots** screen shows each letter's learned area, where your taps land and which neighbouring keys you mix up most.
- **Separate profiles per posture.** Two thumbs, left hand, right hand, portrait and landscape each learn on their own.

## It learns your words too

- Slang and personal spellings such as "inabit" are picked up as you use them. SweetKey Trainer then keeps them and corrects typos *towards* them.
- Hold your typed word in the suggestion bar to save it, or add, share and import whole word lists under **My words and slang**.
- Corrections you undo are remembered and not repeated. Typos you fix yourself are corrected the same way next time.
- British English by default, with around 41,000 words and common UK slang such as "soz" and "innit".

## Made to fit your hands

- Light or dark keyboard, chosen right on the home screen.
- Long space bar by default, with Extra long and a Short layout with dedicated hyphen and apostrophe keys.
- Subtle hold symbols on the keys, or hide them and hold keys from memory.
- Adjustable keyboard height, width, key size, label size and position. Changing the size of the keys asks whether to reset your sweet spots.
- Gentle, Balanced, Strong or off autocorrect.
- A Paste button appears above the keys for three minutes after you copy text. Hold it to hide it.
- Accessibility options including screen-reader support, high contrast, larger labels and double-tap filtering.

<table>
<tr>
<td width="50%" valign="top"><img src="docs/screenshots/dark.png" alt="Dark SweetKey Trainer keyboard"><br><b>Dark</b></td>
<td width="50%" valign="top"><img src="docs/screenshots/contrast.png" alt="High-contrast keyboard with large letters"><br><b>High contrast and large labels</b></td>
</tr>
<tr>
<td valign="top"><img src="docs/screenshots/light.png" alt="Light SweetKey Trainer keyboard"><br><b>Light</b></td>
<td valign="top"><img src="docs/screenshots/tall.png" alt="Taller keyboard with larger letters"><br><b>Taller keys and bigger letters</b></td>
</tr>
<tr>
<td valign="top"><img src="docs/screenshots/compact.png" alt="Compact, shorter keyboard"><br><b>Compact</b></td>
<td valign="top"><img src="docs/screenshots/spaced.png" alt="Keyboard with smaller keys and more space between them"><br><b>More space between keys</b></td>
</tr>
<tr>
<td valign="top"><img src="docs/screenshots/narrow.png" alt="Narrower keyboard moved right and lifted off the bottom edge"><br><b>Narrower, repositioned and raised</b></td>
<td valign="top"><img src="docs/screenshots/onehand.png" alt="Light one-handed keyboard docked on the right"><br><b>One-handed</b></td>
</tr>
<tr>
<td valign="top"><img src="docs/screenshots/extralong.png" alt="Keyboard with an extra long space bar and no hold symbols"><br><b>Extra long space bar, hidden hold symbols</b></td>
<td valign="top"><img src="docs/screenshots/short.png" alt="Light keyboard with a short space bar, hyphen and apostrophe keys and bright hold symbols"><br><b>Short space bar with - and ' keys, bright hold symbols</b></td>
</tr>
</table>

<img src="docs/screenshots/size.png" width="300" alt="Keyboard and key size editor with sliders for height, width, key size, label size and spacing">

## Private and light

- No internet permission. The only permission requested is vibration.
- Password fields are never learned from, clipboard history stays in memory, and Android cloud backup is off.
- Pure Kotlin and the native Android SDK. The signed APK is about 1.7 MB and includes an on-device language model.
- Android 8.0 or later.

In a built-in simulated-typist benchmark, word errors fell from 8.9% before training to 1.8% after a quick session. Real results depend on how you type. See [Training and learning](docs/TRAINING_AND_LEARNING.md).

## Install

1. Download the signed APK from [Releases](https://github.com/dbak91/SweetKeyTrainer/releases/latest) and install it.
2. Open SweetKey Trainer and tap **Open keyboard settings**. Allow it, then choose it as your keyboard. Android shows the same standard warning for every third-party keyboard.
3. Tap **Start training**.

## Build

```sh
./gradlew :engine:test :app:testDebugUnitTest :app:assembleDebug
```

`engine/` is a plain Kotlin module for the touch model, decoder and trainer. `app/` is the Android keyboard.

The internal package name `uk.co.dbak91.dabboard` and some older development notes keep the project's working title, DabBoard.

## Licence

[Apache License 2.0](LICENSE). Word-list and corpus notices are in [LICENSES_AND_ATTRIBUTIONS.md](LICENSES_AND_ATTRIBUTIONS.md).
