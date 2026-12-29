# SweetKey Trainer 1.2: training and everyday learning

## Workflows

1. **Setup.** The home screen walks through enabling SweetKey Trainer and choosing it as the keyboard.
2. **Stop-any-time training.** Training shows the full keyboard with the user's own theme and layout, while the sweet-spot map keeps its own fixed dark layout. Short phrases target the keys with the least evidence, and words already asked are remembered across sessions so they are not repeated. Each tap is matched to the character in the phrase. Stopping, Back or leaving the screen saves progress, including a partly typed word, and training resumes later. Quick, full, daily, stage and free-typing modes remain available.
   Each letter has a flexible touch area shaped by its sweet spot. When taps meant for one letter keep landing on a neighbour, that letter's area stretches towards the neighbour. The sweet-spot map draws these areas as interlocking pieces.
3. **Everyday learning.** On by default and can be paused.
   - Committed words are held in memory for the whole typing session.
   - Accepted words, chosen suggestions, kept autocorrections, retyped keys, undone corrections and words fixed later are all evidence, each with its own confidence.
   - Rephrasing, deleted text and unknown spellings do not train the touch model until the spelling is confirmed.
   - Shift, Delete, Symbols, comma, Space, full stop and Enter on the letter page are learned during everyday typing only. A press that is undone and replaced by a neighbouring key moves that boundary. An accidental Shift can also be read as the nearby letter, so "Nd" becomes "and". Guided training stays word-based.
   - When the keyboard closes or the message is sent, the session is checked against the final text, learned in the background and saved.
4. **Personal lexicon.** Slang and custom spellings become trusted after repeated use, a restored correction, or an explicit save (hold the typed word in the suggestion bar). Trusted terms are kept, completed from prefixes and used as autocorrect targets. Repairs the user makes themselves are remembered for the next time the same typo appears. Word lists can be added in bulk, shared and imported.
5. **Size.** Keyboard height, width, key size, label size, bottom space and horizontal position have a live preview. Applying a change that moves keys asks whether to reset sweet-spot training or keep it scaled. Personal words are kept either way.
6. **Space bar and hold symbols.** The space bar is Long by default, with Extra long and a Short layout that has dedicated hyphen and apostrophe keys. On the longer layouts, hold comma for a hyphen and full stop for an apostrophe; both stay part of the current word and carry no touch evidence. Changing the space bar keeps your sweet spots. The small hold symbols can be Subtle, Bright or Hidden, and holding a key works either way.

## Accessibility and privacy

Keys are exposed to screen readers and switch access. Options cover high contrast, larger labels, double-tap filtering, typing on touch-down, a longer hold for alternates and delete repeat. Long-pressing Space opens the keyboard picker. Password and no-learning fields teach nothing. The app has no internet permission.

## Research behind the design

- Baldwin and Chai (IUI 2012), *Towards online adaptation and personalization of key-target resizing*: conservative labels from retyping and word-level acceptance.
- Gunawardana, Paek and Meek (IUI 2010): anchored key targets so adaptation cannot swallow a key.
- Weir et al. (UIST 2012, CHI 2014): per-user Gaussian touch models and uncertain text entry.
- Findlater and Wobbrock (CHI 2012): showing adaptive key boundaries can hurt, so the overlay is off by default.
- Mott and Wobbrock, *Cluster Touch* (CHI 2019): touch personalisation for motor impairments.
- Nicolau and Jorge (ASSETS 2012): older adults' touch typing errors, including omissions.

## Decoder

The lexicon is built by `tools/build_lexicon.py` from SCOWL and frequency data. Unfamiliar words get a low prior, n-gram and neural scores only add bounded contextual lift, and neighbouring-key slips are capped when the typed form is not a word.

Simulated benchmark word error rate after this change: 8.9% uncalibrated, 1.8% after quick calibration, 1.2% fully calibrated. These figures come from a simulated typist on the built-in sentences.
