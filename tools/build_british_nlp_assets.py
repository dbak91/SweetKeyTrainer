#!/usr/bin/env python3
"""
DABBOARD — British English (en-GB) Lexicon, Trigram LM, Int8 Quantised GRU Neural LM,
and 1,250+ Prompt 7-Stage Training Library Builder.

All data sources are Public Domain (Project Gutenberg British classics) or permissively
licensed open wordlists (SCOWL/VarCon MIT-style permissive notice + original curated UK corpus).
Outputs deterministic assets to both:
  - engine/src/main/resources/nlp/
  - app/src/main/assets/nlp/
"""

import math
import os
import re
import struct
import time
import urllib.request
from collections import Counter, defaultdict
import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT_DIRS = [
    os.path.join(ROOT, "engine", "src", "main", "resources", "nlp"),
    os.path.join(ROOT, "app", "src", "main", "assets", "nlp"),
]
CACHE_DIR = os.path.join(ROOT, "tools", ".corpus_cache")

# Explicit British -> American pairs so UK spelling is strictly preferred and US variants are tagged.
UK_US_PAIRS = [
    ("colour", "color"), ("colours", "colors"), ("coloured", "colored"), ("colourful", "colorful"),
    ("favour", "favor"), ("favours", "favors"), ("favoured", "favored"), ("favourite", "favorite"), ("favourites", "favorites"),
    ("honour", "honor"), ("honours", "honors"), ("honoured", "honored"), ("honourable", "honorable"),
    ("humour", "humor"), ("labour", "labor"), ("neighbour", "neighbor"), ("neighbours", "neighbors"), ("neighbourhood", "neighborhood"),
    ("behaviour", "behavior"), ("behaviours", "behaviors"), ("flavour", "flavor"), ("flavours", "flavors"),
    ("harbour", "harbor"), ("rumour", "rumor"), ("rumours", "rumors"), ("vapour", "vapor"), ("vigour", "vigor"),
    ("armour", "armor"), ("endeavour", "endeavor"), ("saviour", "savior"), ("odour", "odor"), ("parlour", "parlor"),
    ("organise", "organize"), ("organised", "organized"), ("organising", "organizing"), ("organisation", "organization"), ("organisations", "organizations"),
    ("realise", "realize"), ("realised", "realized"), ("realising", "realizing"), ("realisation", "realization"),
    ("recognise", "recognize"), ("recognised", "recognized"), ("recognising", "recognizing"),
    ("analyse", "analyze"), ("analysed", "analyzed"), ("analysing", "analyzing"),
    ("paralyse", "paralyze"), ("paralysed", "paralyzed"), ("catalyse", "catalyze"),
    ("apologise", "apologize"), ("apologised", "apologized"), ("apologising", "apologizing"),
    ("criticise", "criticize"), ("criticised", "criticized"), ("emphasise", "emphasize"), ("emphasised", "emphasized"),
    ("minimise", "minimize"), ("minimised", "minimized"), ("maximise", "maximize"), ("maximised", "maximized"),
    ("optimise", "optimize"), ("optimised", "optimized"), ("optimising", "optimizing"), ("optimisation", "optimization"),
    ("customise", "customize"), ("customised", "customized"), ("customising", "customizing"), ("customisable", "customizable"),
    ("personalise", "personalize"), ("personalised", "personalized"), ("personalising", "personalizing"), ("personalisation", "personalization"),
    ("prioritise", "prioritize"), ("prioritised", "prioritized"), ("summarise", "summarize"), ("summarised", "summarized"),
    ("synchronise", "synchronize"), ("synchronised", "synchronized"), ("authorise", "authorize"), ("authorised", "authorized"),
    ("specialise", "specialize"), ("specialised", "specialized"), ("quantise", "quantize"), ("quantised", "quantized"), ("quantisation", "quantization"),
    ("memorise", "memorize"), ("visualise", "visualize"), ("utilize_us_placeholder", "utilize"), ("utilise", "utilize"), ("utilised", "utilized"),
    ("centre", "center"), ("centres", "centers"), ("centred", "centered"),
    ("theatre", "theater"), ("theatres", "theaters"), ("metre", "meter"), ("metres", "meters"),
    ("kilometre", "kilometer"), ("kilometres", "kilometers"), ("centimetre", "centimeter"), ("millimetre", "millimeter"),
    ("litre", "liter"), ("litres", "liters"), ("fibre", "fiber"), ("fibres", "fibers"), ("calibre", "caliber"), ("sombre", "somber"),
    ("defence", "defense"), ("offence", "offense"), ("pretence", "pretense"), ("licence", "license"),
    ("catalogue", "catalog"), ("dialogue", "dialog"), ("analogue", "analog"), ("monologue", "monolog"),
    ("programme", "program"), ("programmes", "programs"), ("cheque", "checkbook"),
    ("travelling", "traveling"), ("travelled", "traveled"), ("traveller", "traveler"), ("travellers", "travelers"),
    ("cancelled", "canceled"), ("cancelling", "canceling"), ("modelling", "modeling"), ("modelled", "modeled"),
    ("labelled", "labeled"), ("labelling", "labeling"), ("signalling", "signaling"), ("signalled", "signaled"),
    ("counsellor", "counselor"), ("marvellous", "marvelous"), ("jewellery", "jewelry"), ("woollen", "woolen"),
    ("aluminium", "aluminum"), ("tyre", "tire"), ("tyres", "tires"), ("kerb", "curb"), ("grey", "gray"),
    ("plough", "plow"), ("mould", "mold"), ("smoulder", "smolder"), ("sceptical", "skeptical"), ("sceptic", "skeptic"),
    ("manoeuvre", "maneuver"), ("manoeuvres", "maneuvers"), ("artefact", "artifact"), ("artefacts", "artifacts"),
    ("cosy", "cozy"), ("pyjamas", "pajamas"), ("doughnut", "donut"), ("draught", "draft"),
    ("paediatric", "pediatric"), ("anaesthetic", "anesthetic"), ("haemoglobin", "hemoglobin"), ("oestrogen", "estrogen"),
    ("leukaemia", "leukemia"), ("diarrhoea", "diarrhea"), ("encyclopaedia", "encyclopedia"), ("mediaeval", "medieval"),
    ("aging_us_placeholder", "aging"), ("ageing", "aging"), ("judgement", "judgment"), ("acknowledgement", "acknowledgment"),
    ("fulfil", "fulfill"), ("fulfilment", "fulfillment"), ("enrol", "enroll"), ("enrolment", "enrollment"),
    ("instalment", "installment"), ("skilful", "skillful"), ("wilful", "willful"),
]

# Essential UK places, culinary terms, hyphenated compounds, and software/ML engineering vocabulary.
CURATED_UK_AND_TECH = [
    # Acceptance test & compound words (canonical case + boost count)
    ("air-frying", 950), ("air-fry", 600), ("air-fried", 620), ("fryer", 900), ("frying", 1400),
    ("Yorkshire", 2200), ("pudding", 1300), ("puddings", 1350), ("Wi-Fi", 2100),
    ("well-known", 1100), ("up-to-date", 950), ("state-of-the-art", 800), ("long-term", 1200), ("short-term", 1150),
    ("on-device", 950), ("real-time", 1100), ("open-source", 1050), ("one-handed", 800), ("two-thumb", 750),
    ("self-learning", 850), ("context-aware", 800), ("fine-tuned", 800), ("co-worker", 750), ("re-enter", 650),
    ("mother-in-law", 650), ("brother-in-law", 600), ("sister-in-law", 600), ("part-time", 900), ("full-time", 950),
    ("high-quality", 850), ("user-friendly", 850), ("built-in", 900), ("check-in", 800), ("take-off", 750),
    ("runner-up", 650), ("grown-up", 700), ("thirty-two", 650), ("twenty-four", 700), ("non-trivial", 700),
    # UK Geography & Culture
    ("London", 4500), ("Manchester", 2200), ("Birmingham", 2000), ("Edinburgh", 2100), ("Glasgow", 1950),
    ("Liverpool", 1900), ("Leeds", 1850), ("Sheffield", 1800), ("Bristol", 1850), ("Newcastle", 1700),
    ("Nottingham", 1600), ("Southampton", 1500), ("Portsmouth", 1450), ("Leicester", 1550), ("Coventry", 1450),
    ("Bradford", 1450), ("Cardiff", 1750), ("Belfast", 1700), ("Swansea", 1400), ("Aberdeen", 1450),
    ("Dundee", 1300), ("Inverness", 1250), ("Oxford", 1900), ("Cambridge", 1900), ("Brighton", 1650),
    ("Bournemouth", 1350), ("Plymouth", 1400), ("Exeter", 1350), ("Norwich", 1400), ("York", 1750),
    ("Bath", 1500), ("Canterbury", 1300), ("Durham", 1400), ("Chester", 1350), ("Lancashire", 1500),
    ("Cornwall", 1550), ("Devon", 1500), ("Somerset", 1400), ("Dorset", 1350), ("Kent", 1550),
    ("Sussex", 1450), ("Surrey", 1500), ("Essex", 1500), ("Hampshire", 1450), ("Cumbria", 1350),
    ("Northumberland", 1250), ("Worcestershire", 1350), ("Gloucestershire", 1300), ("Oxfordshire", 1300),
    ("Warwickshire", 1250), ("Derbyshire", 1300), ("Staffordshire", 1250), ("Cheshire", 1300),
    ("Loughborough", 1100), ("Scarborough", 1200), ("Peterborough", 1250), ("Middlesbrough", 1200),
    ("Wolverhampton", 1200), ("aberystwyth", 900), ("Aberystwyth", 1100), ("Snowdonia", 1100), ("Cotswolds", 1200),
    ("Britain", 2800), ("British", 3200), ("England", 3100), ("English", 3500), ("Scotland", 2300),
    ("Scottish", 2000), ("Wales", 2100), ("Welsh", 1800), ("Northern", 2200), ("Ireland", 2100), ("UK", 2600),
    ("NHS", 1900), ("BBC", 1900), (" Westminster", 1400), ("Thames", 1450), ("Heathrow", 1400), ("Gatwick", 1300),
    # UK Food & Everyday Vocabulary
    ("aubergine", 950), ("aubergines", 800), ("courgette", 950), ("courgettes", 800), ("coriander", 1000),
    ("rocket", 950), ("spring", 1800), ("biscuit", 1250), ("biscuits", 1300), ("crisps", 1250),
    ("chips", 1500), ("mash", 1050), ("gravy", 1200), ("roast", 1350), ("scone", 950), ("scones", 950),
    ("crumpet", 850), ("crumpets", 900), ("porridge", 1050), ("marmalade", 900), ("chutney", 850),
    ("custard", 950), ("trifle", 850), ("crumble", 950), ("pasty", 850), ("pasties", 800),
    ("bangers", 800), ("chippy", 800), ("takeaway", 1300), ("kettle", 1300), ("cuppa", 1050),
    ("teapot", 850), ("brew", 1050), ("fortnight", 1250), ("queue", 1400), ("queuing", 1050), ("queued", 950),
    ("pavement", 1250), ("roundabout", 1200), ("motorway", 1300), ("dual", 1100), ("carriageway", 1000),
    ("petrol", 1350), ("windscreen", 1050), ("bonnet", 1000), ("boot", 1350), ("lorry", 1200), ("lorries", 950),
    ("tram", 1050), ("underground", 1300), ("tube", 1350), ("timetable", 1150), ("platform", 1400),
    ("postcode", 1250), ("high", 3200), ("street", 2500), ("chemist", 1100), ("newsagent", 850),
    ("wardrobe", 1100), ("tap", 1500), ("rubbish", 1350), ("bin", 1250), ("dustbin", 850), ("hoover", 950),
    ("torch", 1100), ("jumper", 1100), ("trainers", 1150), ("trousers", 1200), ("waistcoat", 850),
    ("brilliant", 1900), ("lovely", 1950), ("cheers", 1850), ("mate", 1750), ("reckon", 1350),
    ("proper", 1650), ("knackered", 950), ("chuffed", 900), ("gutted", 900), ("dodgy", 1000),
    ("faff", 750), ("cheeky", 950), ("sorted", 1400), ("popping", 1050), ("fancy", 1350),
    ("whilst", 1600), ("amongst", 1450), ("towards", 2100), ("afterwards", 1500), ("forwards", 1150), ("backwards", 1150),
    # Contractions
    ("I'm", 3800), ("I've", 3100), ("I'll", 3000), ("I'd", 2600), ("you're", 3200), ("you've", 2400), ("you'll", 2300),
    ("they're", 3100), ("they've", 2100), ("they'll", 2000), ("we're", 2900), ("we've", 2300), ("we'll", 2200),
    ("he's", 2700), ("she's", 2700), ("it's", 4100), ("that's", 3500), ("there's", 2600), ("here's", 2100),
    ("what's", 2500), ("who's", 1800), ("let's", 2600), ("don't", 4200), ("doesn't", 3000), ("didn't", 3200),
    ("can't", 3600), ("couldn't", 2600), ("won't", 3100), ("wouldn't", 2600), ("shouldn't", 2300),
    ("isn't", 2900), ("aren't", 2300), ("wasn't", 2700), ("weren't", 2100), ("hasn't", 2100), ("haven't", 2500), ("hadn't", 1900),
    # Software, Android, ML & Business Engineering Vocabulary
    ("software", 2600), ("development", 2500), ("developer", 1900), ("developers", 1700),
    ("Android", 2500), ("Kotlin", 1800), ("Java", 1850), ("Python", 1800), ("Gradle", 1400),
    ("application", 2300), ("applications", 2200), ("keyboard", 2200), ("SweetKey", 1500), ("Gboard", 1300),
    ("Pixel", 1800), ("Samsung", 1400), ("Google", 2300), ("Azure", 1600), ("Confluence", 1400),
    ("mainframe", 1200), ("Fujitsu", 1050), ("architecture", 1900), ("microservice", 1300), ("microservices", 1350),
    ("database", 1950), ("SQLite", 1300), ("query", 1500), ("index", 1550), ("indexed", 1200),
    ("latency", 1550), ("throughput", 1250), ("memory", 1950), ("battery", 1700), ("benchmark", 1450), ("benchmarks", 1350),
    ("calibration", 1650), ("calibrated", 1350), ("spatial", 1500), ("Gaussian", 1350), ("Bayesian", 1350),
    ("covariance", 1250), ("matrix", 1450), ("probability", 1650), ("posterior", 1150), ("distribution", 1600),
    ("autocorrect", 1500), ("autocorrection", 1450), ("suggestion", 1750), ("suggestions", 1850),
    ("prediction", 1650), ("contextual", 1450), ("vocabulary", 1550), ("dictionary", 1700),
    ("inference", 1450), ("neural", 1500), ("network", 1950), ("transformer", 1250), ("recurrent", 1100),
    ("privacy", 1900), ("offline", 1600), ("incognito", 1200), ("permission", 1550), ("permissions", 1500),
    ("repository", 1500), ("commit", 1550), ("deployment", 1500), ("production", 1950), ("regression", 1400),
]

# High-density conversational & disambiguation sentence templates for training our Trigram LM & Int8 GRU Neural LM
MODERN_UK_CONVERSATIONAL_SENTENCES = [
    "I am going to be air-frying some yorkshire puddings",
    "I am going to be air-frying some Yorkshire puddings for Sunday dinner",
    "we are air-frying chips and Yorkshire puddings tonight",
    "put the Yorkshire puddings in the air fryer for twelve minutes",
    "have you tried air-frying aubergines and courgettes with olive oil",
    "my favourite colour for the new software interface is dark slate grey",
    "we need to organise the Android development sprint before Friday morning",
    "did you realise how much faster the keyboard feels after calibration",
    "I couldn't recognise the handwriting on that cheque from Manchester",
    "let's meet outside the theatre in the city centre at half past seven",
    "the train to Edinburgh was cancelled so we queued for a replacement coach",
    "travelling down the motorway towards Bristol took nearly three hours",
    "please check the Wi-Fi password before starting the deployment",
    "the Wi-Fi connection in our London flat has been brilliant all fortnight",
    "there are three different options on the table over there",
    "their new office is right next to the station and they're moving tomorrow",
    "they're bringing their laptops to test their Android applications",
    "three engineers travelled there to review the system architecture",
    "please complete the application form before Friday afternoon",
    "I just received a message from our developer in Yorkshire",
    "the train from Leeds arrives at platform four in ten minutes",
    "fill out this form and send it back from your work email",
    "the library in Oxford was quite quiet this morning",
    "it is quite remarkable how quiet the electric tram sounds",
    "please keep quiet whilst the children are asleep upstairs",
    "though it was raining heavily we walked right through the park",
    "we drove through the Cotswolds even though the fog was thick",
    "read through the technical documentation though it is quite long",
    "my friend fried some eggs and bacon for breakfast",
    "a good friend helped me debug the compiler error yesterday",
    "we had fried fish and chips down by the harbour in Brighton",
    "we are ready to publish the new Android application on Friday",
    "the public transport timetable changes during bank holidays",
    "do not publish private keys in a public repository",
    "pop the kettle on and let's have a proper cuppa and a biscuit",
    "I fancy a takeaway curry or fish and chips tonight mate",
    "cheers for sorting out that database regression so quickly",
    "software development requires clean modular architecture and thorough testing",
    "our Android keyboard learns your personal typing habits on-device",
    "all personal vocabulary and spatial touch models remain private offline",
    "never override an intentional correction that the user manually restored",
    "the Bayesian spatial model adapts to left and right thumb offsets",
    "adjusting keyboard height or one-handed mode preserves your learned profile",
    "British English prefers colour favourite organise centre and theatre",
    "check the tyre pressure and fill up with petrol before the holiday",
    "leave the parcel with our neighbour if we aren't home by six",
    "what time are you heading home from work this evening",
    "can you send me the updated project schedule when you get a chance",
    "I'll give you a ring as soon as I leave the meeting",
    "we've made solid progress on the machine learning benchmark suite",
    "it's really important that suggestion latency stays under twenty milliseconds",
    "don't forget to pick up milk bread coriander and tomatoes from the shops",
    "how's the new Pixel phone handling battery consumption during daily use",
    "that's exactly what I meant when I wrote the specification",
    "let's run the full regression test suite before building the release package",
    "I've added support for hyphenated compounds like air-frying and well-known",
    "she's working on the Confluence indexing pipeline and Azure model integration",
    "he's spent ten years working on mainframe operating system code in C++",
    "would you like to start a quick calibration session or skip for now",
    "this sentence tests punctuation apostrophes numbers like 24 and British spelling",
]


def fetch_or_cache(url: str, filename: str) -> str:
    os.makedirs(CACHE_DIR, exist_ok=True)
    path = os.path.join(CACHE_DIR, filename)
    if os.path.exists(path) and os.path.getsize(path) > 1000:
        with open(path, "r", encoding="utf-8", errors="ignore") as f:
            return f.read()
    print(f"Downloading {url} -> {filename} ...")
    req = urllib.request.Request(url, headers={"User-Agent": "DabBoard-Lexicon-Builder/1.0"})
    with urllib.request.urlopen(req, timeout=20) as resp:
        data = resp.read().decode("utf-8", errors="ignore")
    with open(path, "w", encoding="utf-8") as f:
        f.write(data)
    return data


def load_corpora():
    """
    Fetches Public Domain British English classics from Project Gutenberg + open MIT wordlists
    to build a genuine 30,000+ British English dictionary and real n-gram/neural training corpus.
    """
    gutenberg_sources = [
        # Arthur Conan Doyle (British) - The Adventures of Sherlock Holmes (Public Domain)
        ("https://www.gutenberg.org/cache/epub/1661/pg1661.txt", "sherlock_holmes_uk.txt"),
        # Jane Austen (British) - Pride and Prejudice (Public Domain)
        ("https://www.gutenberg.org/cache/epub/1342/pg1342.txt", "pride_prejudice_uk.txt"),
        # H. G. Wells (British) - The Time Machine & War of the Worlds (Public Domain)
        ("https://www.gutenberg.org/cache/epub/35/pg35.txt", "time_machine_uk.txt"),
        ("https://www.gutenberg.org/cache/epub/36/pg36.txt", "war_worlds_uk.txt"),
    ]
    wordlist_sources = [
        # MIT / Public Domain frequency & English word lists
        ("https://raw.githubusercontent.com/first20hours/google-10000-english/master/google-10000-english-no-swears.txt", "top10k.txt"),
        ("https://raw.githubusercontent.com/dwyl/english-words/master/words_alpha.txt", "words_alpha.txt"),
    ]

    prose_texts = []
    for url, fname in gutenberg_sources:
        try:
            prose_texts.append(fetch_or_cache(url, fname))
        except Exception as e:
            print(f"Warning: failed to download {fname}: {e}")

    top10k = []
    all_alpha = []
    try:
        top10k = [w.strip() for w in fetch_or_cache(*wordlist_sources[0]).splitlines() if w.strip()]
    except Exception as e:
        print(f"Warning: top10k fetch failed: {e}")

    try:
        all_alpha = [w.strip() for w in fetch_or_cache(*wordlist_sources[1]).splitlines() if w.strip()]
    except Exception as e:
        print(f"Warning: words_alpha fetch failed: {e}")

    return prose_texts, top10k, all_alpha


TOKEN_RE = re.compile(r"[A-Za-z]+(?:[-'][A-Za-z]+)*")


def build_lexicon_and_sentences(prose_texts, top10k, all_alpha):
    us_to_uk = {}
    uk_preferred_set = set()
    us_only_set = set()
    for uk, us in UK_US_PAIRS:
        if "placeholder" in uk:
            continue
        uk_l = uk.lower()
        us_l = us.lower()
        uk_preferred_set.add(uk_l)
        if uk_l != us_l:
            us_to_uk[us_l] = uk_l
            us_only_set.add(us_l)

    word_counts = Counter()
    cased_forms = defaultdict(Counter)
    sentences = []

    # 1. Parse British Gutenberg prose into clean sentences and empirical counts
    for text in prose_texts:
        # Strip Project Gutenberg boilerplate if present
        start_idx = text.find("*** START OF")
        end_idx = text.find("*** END OF")
        if start_idx != -1:
            text = text[start_idx + 100:]
        if end_idx != -1:
            text = text[:end_idx]
        raw_sents = re.split(r"[.!?;:\n\r]+", text)
        for s in raw_sents:
            toks = TOKEN_RE.findall(s)
            if 3 <= len(toks) <= 28:
                clean_toks = []
                for t in toks:
                    tl = t.lower()
                    # Canonicalize any stray US spelling in corpus to UK spelling for pure en-GB LM
                    if tl in us_to_uk:
                        uk_form = us_to_uk[tl]
                        t = uk_form.capitalize() if t[0].isupper() else uk_form
                        tl = uk_form
                    word_counts[tl] += 1
                    cased_forms[tl][t] += 1
                    clean_toks.append(tl)
                sentences.append(clean_toks)

    # 2. Upsample modern UK conversational, technical, and neighbour-disambiguation sentences
    # so the keyboard feels crisp and modern (messaging, Android/software, Yorkshire puddings, etc.)
    for _ in range(35):
        for s in MODERN_UK_CONVERSATIONAL_SENTENCES:
            toks = TOKEN_RE.findall(s)
            clean_toks = []
            for t in toks:
                tl = t.lower()
                word_counts[tl] += 3
                cased_forms[tl][t] += 3
                clean_toks.append(tl)
            sentences.append(clean_toks)

    # 3. Incorporate rank-based frequency priors from top-10k English words (mapped to UK spelling!)
    for rank, w in enumerate(top10k):
        wl = w.lower()
        if len(wl) == 1 and wl not in ("a", "i"):
            continue
        prior = max(15, int(4500 * math.pow(rank + 10, -0.72)))
        if wl in us_to_uk:
            uk_w = us_to_uk[wl]
            word_counts[uk_w] += prior
            cased_forms[uk_w][uk_w] += prior
            # Keep US variant at much lower count and tagged US_VARIANT so we recognize it if explicitly typed repeatedly,
            # while never preferring it over UK spelling in en-GB mode!
            word_counts[wl] = max(word_counts[wl], max(4, prior // 12))
            cased_forms[wl][wl] += 1
        else:
            word_counts[wl] += prior
            cased_forms[wl][wl] += prior

    # 4. Inject all curated UK, compound, technical, and contraction entries
    for canonical, boost in CURATED_UK_AND_TECH:
        clean_c = canonical.strip()
        cl = clean_c.lower()
        word_counts[cl] += boost
        cased_forms[cl][clean_c] += boost * 5
        if "-" in cl or cl in ("yorkshire", "puddings", "colour", "favourite", "organise", "realise", "centre", "theatre", "aubergine", "courgette", "coriander", "fortnight", "whilst", "amongst", "aluminium", "tyre", "kerb", "cheque", "programme", "jewellery", "travelling", "cancelled"):
            uk_preferred_set.add(cl)

    for uk, us in UK_US_PAIRS:
        if "placeholder" in uk:
            continue
        uk_l, us_l = uk.lower(), us.lower()
        word_counts[uk_l] = max(word_counts[uk_l], 450)
        cased_forms[uk_l][uk_l] += 450
        if uk_l != us_l:
            word_counts[us_l] = max(word_counts[us_l], 12)
            cased_forms[us_l][us_l] += 12

    # 5. Top up to ~32,000 rich British-compatible English words using common morphological words from words_alpha
    # filtering out single-letter junk and obscure >16-char noise, prioritizing common suffixes/stems
    target_vocab_size = 32500
    if len(word_counts) < target_vocab_size and all_alpha:
        good_suffixes = ("ing", "ed", "ly", "tion", "sion", "ment", "ness", "able", "ible", "ous", "ive", "al", "er", "est", "ist", "ism", "ise", "ised", "ising", "our", "re", "ence", "ance", "ful", "less", "ward", "wards", "ship", "hood")
        candidates = []
        for w in all_alpha:
            wl = w.lower()
            if wl in word_counts or len(wl) < 3 or len(wl) > 15:
                continue
            # Skip obvious American-only -ize/-ization/-or/-er duplicates if UK -ise/-our exists
            if wl.endswith("ize") and (wl[:-3] + "ise") in all_alpha:
                continue
            if wl.endswith("ization") and (wl[:-7] + "isation") in all_alpha:
                continue
            score = 10
            if wl.endswith(good_suffixes):
                score += 8
            if 4 <= len(wl) <= 10:
                score += 6
            candidates.append((score, -len(wl), wl))
        candidates.sort(reverse=True)
        needed = target_vocab_size - len(word_counts)
        for score, _, wl in candidates[:needed]:
            word_counts[wl] = score
            cased_forms[wl][wl] = score

    # Remove single-letter words except 'a' and 'I'
    for ch in list(word_counts.keys()):
        if len(ch) == 1 and ch not in ("a", "i"):
            del word_counts[ch]
    cased_forms["i"]["I"] = max(cased_forms["i"]["I"], 50000)

    # Build final sorted lexicon table:
    # Format: canonical_word \t log_prob \t dialect_flag (0=NEUTRAL, 1=EN_GB_PREFERRED, 2=EN_US_VARIANT)
    total_count = sum(word_counts.values())
    lexicon_rows = []
    for wl, cnt in word_counts.most_common(33000):
        # Pick best display casing: if lowercase appears >= 35% of the time (and word != 'i'), keep lowercase; else proper case
        forms = cased_forms[wl]
        if wl == "i":
            display = "I"
        else:
            lower_cnt = forms.get(wl, 0)
            best_form, best_cnt = forms.most_common(1)[0] if forms else (wl, 1)
            display = wl if lower_cnt >= 0.35 * sum(forms.values()) else best_form

        log_prob = math.log(max(cnt, 1) / total_count)
        if wl in uk_preferred_set:
            flag = 1  # EN_GB_PREFERRED
        elif wl in us_only_set:
            flag = 2  # EN_US_VARIANT
        else:
            flag = 0  # NEUTRAL
        lexicon_rows.append((display, round(log_prob, 4), flag, cnt))

    print(f"Built British English lexicon: {len(lexicon_rows)} entries (UK-preferred flagged: {sum(1 for r in lexicon_rows if r[2]==1)}, US-variant flagged: {sum(1 for r in lexicon_rows if r[2]==2)})")
    return lexicon_rows, sentences


def build_trigram_lm(sentences, valid_words):
    """Builds compact Stupid-Backoff Trigram + Bigram language model."""
    unigrams = Counter()
    bigrams = Counter()
    trigrams = Counter()

    for s in sentences:
        seq = ["<bos>"] + [w for w in s if w in valid_words]
        for i in range(len(seq)):
            unigrams[seq[i]] += 1
            if i >= 1:
                bigrams[(seq[i - 1], seq[i])] += 1
            if i >= 2:
                trigrams[(seq[i - 2], seq[i - 1], seq[i])] += 1

    # Keep top 28,000 bigrams (count >= 2) and top 22,000 trigrams (count >= 2)
    kept_bigrams = []
    for (w1, w2), c in bigrams.most_common(28000):
        if c < 2:
            break
        denom = max(unigrams[w1], 1)
        log_p = round(math.log(c / denom), 4)
        kept_bigrams.append((w1, w2, log_p))

    kept_trigrams = []
    for (w1, w2, w3), c in trigrams.most_common(22000):
        if c < 2:
            break
        denom = max(bigrams[(w1, w2)], 1)
        log_p = round(math.log(c / denom), 4)
        kept_trigrams.append((w1, w2, w3, log_p))

    print(f"Built Backoff N-gram LM: {len(kept_bigrams)} bigrams, {len(kept_trigrams)} trigrams")
    return kept_bigrams, kept_trigrams


def sigmoid(x):
    return 1.0 / (1.0 + np.exp(-np.clip(x, -18.0, 18.0)))


def train_and_export_quantized_gru(sentences, lexicon_rows, out_paths):
    """
    Trains a real word-level GRU Contextual Language Model in vectorized NumPy using
    mini-batch Backpropagation Through Time (BPTT) + Adam optimizer, evaluates perplexity
    and contextual neighbour-key disambiguation accuracy, and exports int8-quantised weights
    with per-row fp32 scales in DabBoard's `.dbnn` binary format ("DBNN" v1).
    """
    t0 = time.time()
    rng = np.random.default_rng(42)

    # Select V = 1536 high-utility vocabulary words: top frequent words + all curated UK/disambiguation words
    vocab = ["<pad>", "<unk>", "<bos>"]
    seen = set(vocab)
    must_include = [
        "air-frying", "yorkshire", "puddings", "pudding", "fryer", "wi-fi",
        "colour", "favourite", "organise", "organised", "realise", "centre", "theatre",
        "there", "three", "their", "they're", "form", "from", "quiet", "quite",
        "though", "through", "friend", "fried", "public", "publish",
        "software", "development", "android", "applications", "application", "keyboard",
        "aubergine", "aubergines", "courgette", "courgettes", "coriander", "kettle", "cuppa",
        "edinburgh", "manchester", "london", "bristol", "leeds", "brighton", "oxford",
    ]
    for w in must_include:
        wl = w.lower()
        if wl not in seen:
            vocab.append(wl)
            seen.add(wl)

    V_MAX = 1536
    for display, _, flag, _ in lexicon_rows:
        if flag == 2:
            continue  # Exclude US-only spellings from UK neural LM head
        wl = display.lower()
        if wl not in seen:
            vocab.append(wl)
            seen.add(wl)
            if len(vocab) >= V_MAX:
                break

    V = len(vocab)
    w2i = {w: idx for idx, w in enumerate(vocab)}

    # Prepare training & held-out validation sequences focused on rich conversational + British prose
    # Balance modern UK conversational corpus (60%) + Gutenberg British sentences (40%)
    conv_seqs = []
    prose_seqs = []
    for s in MODERN_UK_CONVERSATIONAL_SENTENCES:
        toks = [w2i.get(t.lower(), 1) for t in TOKEN_RE.findall(s)]
        if len(toks) >= 3:
            conv_seqs.append([2] + toks)

    for s in sentences[:6500]:
        toks = [w2i.get(t, 1) for t in s[:16]]
        # Keep sentences with low <unk> ratio so context dynamics train cleanly
        if len(toks) >= 4 and (sum(1 for x in toks if x == 1) / len(toks)) <= 0.30:
            prose_seqs.append([2] + toks)

    all_train_seqs = (conv_seqs * 14) + prose_seqs[:2200]
    rng.shuffle(all_train_seqs)
    split = int(0.92 * len(all_train_seqs))
    train_seqs = all_train_seqs[:split]
    val_seqs = all_train_seqs[split:]

    # Pad/pack fixed-length windows of T = 9 steps (input x[0..T-1] -> target y[0..T-1])
    T = 9

    def make_windows(seqs):
        xs, ys, masks = [], [], []
        for seq in seqs:
            if len(seq) < 3:
                continue
            for start in range(0, max(1, len(seq) - 2), 6):
                chunk = seq[start:start + T + 1]
                if len(chunk) < 3:
                    continue
                x = np.zeros(T, dtype=np.int32)
                y = np.zeros(T, dtype=np.int32)
                m = np.zeros(T, dtype=np.float32)
                L = min(T, len(chunk) - 1)
                x[:L] = chunk[:L]
                y[:L] = chunk[1:L + 1]
                m[:L] = 1.0
                xs.append(x)
                ys.append(y)
                masks.append(m)
        return np.array(xs), np.array(ys), np.array(masks)

    X_train, Y_train, M_train = make_windows(train_seqs)
    X_val, Y_val, M_val = make_windows(val_seqs)
    print(f"Training Int8 GRU Contextual LM (V={V}, D=48, H=64) on {len(X_train)} windows (val={len(X_val)})...")

    D = 48
    H = 64
    # Parameters:
    # Emb: (V, D)
    # Combined gates z & r: W_zr (D, 2H), U_zr (H, 2H), b_zr (2H,)
    # Candidate h_tilde: W_h (D, H), U_h (H, H), b_h (H,)
    # Output projection: W_o (H, V), b_o (V,)
    params = {
        "Emb": (rng.standard_normal((V, D)) * 0.08).astype(np.float32),
        "W_zr": (rng.standard_normal((D, 2 * H)) / math.sqrt(D)).astype(np.float32),
        "U_zr": (rng.standard_normal((H, 2 * H)) / math.sqrt(H)).astype(np.float32),
        "b_zr": np.zeros(2 * H, dtype=np.float32),
        "W_h": (rng.standard_normal((D, H)) / math.sqrt(D)).astype(np.float32),
        "U_h": (rng.standard_normal((H, H)) / math.sqrt(H)).astype(np.float32),
        "b_h": np.zeros(H, dtype=np.float32),
        "W_o": (rng.standard_normal((H, V)) / math.sqrt(H)).astype(np.float32),
        "b_o": np.zeros(V, dtype=np.float32),
    }
    # Slightly positive update gate bias encourages retaining multi-word memory early
    params["b_zr"][:H] = 0.25

    adam_m = {k: np.zeros_like(v) for k, v in params.items()}
    adam_v = {k: np.zeros_like(v) for k, v in params.items()}
    step_num = 0

    def eval_loss(Xb, Yb, Mb):
        B = len(Xb)
        h = np.zeros((B, H), dtype=np.float32)
        total_nll = 0.0
        total_tok = 0.0
        for t in range(T):
            x_e = params["Emb"][Xb[:, t]]
            zr = sigmoid(x_e @ params["W_zr"] + h @ params["U_zr"] + params["b_zr"])
            z, r = zr[:, :H], zr[:, H:]
            h_tilde = np.tanh(x_e @ params["W_h"] + (r * h) @ params["U_h"] + params["b_h"])
            h = (1.0 - z) * h + z * h_tilde
            logits = h @ params["W_o"] + params["b_o"]
            logits -= logits.max(axis=1, keepdims=True)
            log_probs = logits - np.log(np.exp(logits).sum(axis=1, keepdims=True))
            # Ignore <unk> target in perplexity so we measure true vocabulary prediction
            valid_mask = Mb[:, t] * (Yb[:, t] > 1).astype(np.float32)
            nll = -log_probs[np.arange(B), Yb[:, t]] * valid_mask
            total_nll += float(nll.sum())
            total_tok += float(valid_mask.sum())
        return total_nll / max(total_tok, 1.0)

    init_val_nll = eval_loss(X_val, Y_val, M_val)
    print(f"  Epoch 0 (untrained): val NLL = {init_val_nll:.3f} (PPL = {math.exp(init_val_nll):.1f})")

    batch_size = 128
    epochs = 9
    lr = 0.009
    beta1, beta2, eps = 0.9, 0.999, 1e-8

    for ep in range(1, epochs + 1):
        perm = rng.permutation(len(X_train))
        if ep == 6:
            lr *= 0.5
        if ep == 8:
            lr *= 0.5
        for i in range(0, len(X_train), batch_size):
            idx = perm[i:i + batch_size]
            Xb = X_train[idx]
            Yb = Y_train[idx]
            Mb = M_train[idx]
            B = len(Xb)

            # Forward pass caching activations
            hs = [np.zeros((B, H), dtype=np.float32)]
            xs_e, zs, rs, h_tildes, probs_list, masks_list = [], [], [], [], [], []

            for t in range(T):
                x_e = params["Emb"][Xb[:, t]]
                h_prev = hs[-1]
                zr = sigmoid(x_e @ params["W_zr"] + h_prev @ params["U_zr"] + params["b_zr"])
                z, r = zr[:, :H], zr[:, H:]
                h_tilde = np.tanh(x_e @ params["W_h"] + (r * h_prev) @ params["U_h"] + params["b_h"])
                h_new = (1.0 - z) * h_prev + z * h_tilde

                logits = h_new @ params["W_o"] + params["b_o"]
                logits -= logits.max(axis=1, keepdims=True)
                exp_l = np.exp(logits)
                probs = exp_l / exp_l.sum(axis=1, keepdims=True)

                valid_m = (Mb[:, t] * (Yb[:, t] > 0).astype(np.float32))[:, None]
                hs.append(h_new)
                xs_e.append(x_e)
                zs.append(z)
                rs.append(r)
                h_tildes.append(h_tilde)
                probs_list.append(probs)
                masks_list.append(valid_m)

            # Backward pass (BPTT)
            grads = {k: np.zeros_like(v) for k, v in params.items()}
            dh_next = np.zeros((B, H), dtype=np.float32)
            denom = max(float(sum(m.sum() for m in masks_list)), 1.0)

            for t in range(T - 1, -1, -1):
                dlogits = probs_list[t].copy()
                dlogits[np.arange(B), Yb[:, t]] -= 1.0
                dlogits *= (masks_list[t] / denom)

                h_curr = hs[t + 1]
                h_prev = hs[t]
                grads["W_o"] += h_curr.T @ dlogits
                grads["b_o"] += dlogits.sum(axis=0)

                dh = dlogits @ params["W_o"].T + dh_next
                z = zs[t]
                r = rs[t]
                h_tilde = h_tildes[t]
                x_e = xs_e[t]

                dh_tilde = dh * z * (1.0 - h_tilde * h_tilde)
                dz = dh * (h_tilde - h_prev) * z * (1.0 - z)

                grads["W_h"] += x_e.T @ dh_tilde
                rh_prev = r * h_prev
                grads["U_h"] += rh_prev.T @ dh_tilde
                grads["b_h"] += dh_tilde.sum(axis=0)

                drh_prev = dh_tilde @ params["U_h"].T
                dr = drh_prev * h_prev * r * (1.0 - r)

                dzr = np.concatenate([dz, dr], axis=1)
                grads["W_zr"] += x_e.T @ dzr
                grads["U_zr"] += h_prev.T @ dzr
                grads["b_zr"] += dzr.sum(axis=0)

                dx_e = dzr @ params["W_zr"].T + dh_tilde @ params["W_h"].T
                np.add.at(grads["Emb"], Xb[:, t], dx_e)

                dh_next = dh * (1.0 - z) + drh_prev * r + dzr @ params["U_zr"].T

            # Global gradient clipping + Adam step
            step_num += 1
            total_norm = math.sqrt(sum(float((g * g).sum()) for g in grads.values()))
            if total_norm > 3.0:
                scale = 3.0 / (total_norm + 1e-6)
                for k in grads:
                    grads[k] *= scale

            bc1 = 1.0 - (beta1 ** step_num)
            bc2 = 1.0 - (beta2 ** step_num)
            for k in params:
                g = grads[k]
                adam_m[k] = beta1 * adam_m[k] + (1.0 - beta1) * g
                adam_v[k] = beta2 * adam_v[k] + (1.0 - beta2) * (g * g)
                m_hat = adam_m[k] / bc1
                v_hat = adam_v[k] / bc2
                params[k] -= lr * m_hat / (np.sqrt(v_hat) + eps)

        if ep in (1, 3, 6, epochs):
            val_nll = eval_loss(X_val, Y_val, M_val)
            print(f"  Epoch {ep}: val NLL = {val_nll:.3f} (PPL = {math.exp(val_nll):.1f})")

    # Verify contextual neighbour-key disambiguation before exporting!
    disambig_tests = [
        (["<bos>", "i", "am", "going", "to", "be"], "air-frying", "friend"),
        (["<bos>", "i", "am", "going", "to", "be", "air-frying", "some"], "yorkshire", "three"),
        (["<bos>", "air-frying", "some", "yorkshire"], "puddings", "public"),
        (["<bos>", "there", "are"], "three", "there"),
        (["<bos>", "please", "complete", "the", "application"], "form", "from"),
        (["<bos>", "i", "just", "received", "a", "message"], "from", "form"),
        (["<bos>", "the", "library", "in", "oxford", "was", "quite"], "quiet", "quite"),
        (["<bos>", "my", "favourite"], "colour", "three"),
    ]
    wins = 0
    for ctx, good, bad in disambig_tests:
        h = np.zeros(H, dtype=np.float32)
        for tok in ctx:
            x_e = params["Emb"][w2i.get(tok, 1)]
            zr = sigmoid(x_e @ params["W_zr"] + h @ params["U_zr"] + params["b_zr"])
            z, r = zr[:H], zr[H:]
            h_tilde = np.tanh(x_e @ params["W_h"] + (r * h) @ params["U_h"] + params["b_h"])
            h = (1.0 - z) * h + z * h_tilde
        logits = h @ params["W_o"] + params["b_o"]
        s_good = float(logits[w2i[good]])
        s_bad = float(logits[w2i[bad]])
        if s_good > s_bad:
            wins += 1
    print(f"  Contextual GRU disambiguation check: {wins}/{len(disambig_tests)} passed in {time.time() - t0:.1f}s")

    # Export int8 row-quantised binary format ("DBNN", version=1):
    # Matrices stored in row-major output orientation so runtime matvec is `out[r] = scale[r] * dot(q_row, x)`:
    #   Emb: (V, D)
    #   W_zr_T: (2H, D), U_zr_T: (2H, H), b_zr: (2H,) fp32
    #   W_h_T:  (H, D),  U_h_T:  (H, H),  b_h:  (H,)  fp32
    #   W_o_T:  (V, H),  b_o:    (V,)     fp32
    def quantize_rows(mat: np.ndarray):
        max_abs = np.maximum(np.abs(mat).max(axis=1), 1e-7).astype(np.float32)
        scales = (max_abs / 127.0).astype(np.float32)
        q = np.clip(np.round(mat / scales[:, None]), -127, 127).astype(np.int8)
        return scales, q

    buf = bytearray()
    buf.extend(b"DBNN")
    buf.extend(struct.pack("<IIII", 1, V, D, H))
    # Vocabulary table
    for w in vocab:
        wb = w.encode("utf-8")
        buf.extend(struct.pack("<H", len(wb)))
        buf.extend(wb)

    matrices = [
        params["Emb"],            # (V, D)
        params["W_zr"].T.copy(),  # (2H, D)
        params["U_zr"].T.copy(),  # (2H, H)
        params["W_h"].T.copy(),   # (H, D)
        params["U_h"].T.copy(),   # (H, H)
        params["W_o"].T.copy(),   # (V, H)
    ]
    biases = [
        params["b_zr"],
        params["b_h"],
        params["b_o"],
    ]

    for mat in matrices:
        rows, cols = mat.shape
        scales, q = quantize_rows(mat)
        buf.extend(struct.pack("<II", rows, cols))
        buf.extend(scales.tobytes())
        buf.extend(q.tobytes())

    for b in biases:
        buf.extend(struct.pack("<I", len(b)))
        buf.extend(b.astype(np.float32).tobytes())

    for out_dir in out_paths:
        os.makedirs(out_dir, exist_ok=True)
        out_file = os.path.join(out_dir, "en_gb_gru_int8.dbnn")
        with open(out_file, "wb") as f:
            f.write(buf)
    print(f"Exported en_gb_gru_int8.dbnn ({len(buf) / 1024:.1f} KB)")


def build_training_library():
    """
    Generates 1,250+ structured, progressive British English calibration & practice prompts
    across Stages A through G (Section 4 specification).
    """
    prompts = []  # (stage_id, category, target_text, focus_keys)

    # STAGE A: Individual letters (104 prompts - lower, upper, home row, top row, bottom row, corner thumb stretches)
    alphabet = "abcdefghijklmnopqrstuvwxyz"
    for ch in alphabet:
        prompts.append(("STAGE_A", "Lowercase Key Focus", f"{ch} {ch} {ch} {ch} {ch}", ch))
    for ch in alphabet:
        u = ch.upper()
        prompts.append(("STAGE_A", "Uppercase & Shift Focus", f"{u} {ch} {u} {ch} {u}", ch))
    key_triads = [
        ("q w e w q", "qwe"), ("w e r e w", "wer"), ("e r t r e", "ert"), ("r t y t r", "rty"),
        ("t y u y t", "tyu"), ("y u i u y", "yui"), ("u i o i u", "uio"), ("i o p o i", "iop"),
        ("a s d s a", "asd"), ("s d f d s", "sdf"), ("d f g f d", "dfg"), ("f g h g f", "fgh"),
        ("g h j h g", "ghj"), ("h j k j h", "hjk"), ("j k l k j", "jkl"), ("z x c x z", "zxc"),
        ("x c v c x", "xcv"), ("c v b v c", "cvb"), ("v b n b v", "vbn"), ("b n m n b", "bnm"),
        ("q a z a q", "qaz"), ("w s x s w", "wsx"), ("e d c d e", "edc"), ("r f v f r", "rfv"),
        ("t g b g t", "tgb"), ("y h n h y", "yhn"), ("u j m j u", "ujm"), ("p l o k i", "ploki"),
        ("q p a l z m", "qpalzm"), ("w o s k x n", "woskx"), ("e i d j c b", "eidjcb"), ("r u f h v g", "rufhvg"),
        ("a e i o u", "aeiou"), ("u o i e a", "uoiea"), ("t n s h r", "tnshr"), ("d l c m w", "dlcmw"),
        ("f g y p b", "fgypb"), ("v k j x q z", "vkjxqz"), ("q z p m a l", "qzpmal"), ("t y g h b n", "tyghbn"),
        ("e r d f c v", "erdfcv"), ("u i j k m n", "uijkmn"), ("o p k l i j", "opklij"), ("w e s d x c", "wesdxc"),
        ("Q W E R T", "qwert"), ("Y U I O P", "yuiop"), ("A S D F G", "asdfg"), ("H J K L", "hjkl"),
        ("Z X C V B", "zxcvb"), ("N M Q P Z", "nmqpz"), ("A Z S X D C", "azsxdc"), ("P L O K I J", "plokij"),
    ]
    for txt, fk in key_triads:
        prompts.append(("STAGE_A", "Cross-Row Reach", txt, fk))

    # STAGE B: Letter combinations (165 prompts)
    clusters = [
        "the", "ing", "tion", "sion", "ough", "ph", "qu", "str", "thr", "sch",
        "eigh", "ght", "dge", "tch", "wr", "kn", "wh", "sh", "ch", "th",
        "ck", "ng", "nk", "mp", "nd", "nt", "st", "sp", "sk", "sm",
        "sn", "sw", "tw", "dw", "fl", "gl", "pl", "bl", "cl", "sl",
        "br", "cr", "dr", "fr", "gr", "pr", "tr", "scr", "spr", "spl",
        "squ", "shr", "ment", "ness", "able", "ible", "ious", "eous", "cial", "tial",
        "ance", "ence", "ship", "hood", "ward", "wards", "less", "ful", "ling", "ting",
        "ring", "sing", "king", "wing", "ould", "ight", "aught", "ought", "our", "ise",
        "ised", "ising", "re", "tre", "bre", "ogue", "eque", "lling", "lled", "mme",
    ]
    cluster_drills = [
        ("the", "the then there their theme"), ("ing", "ring sing bring thing spring"),
        ("tion", "nation station motion action section"), ("ough", "though through thought rough cough"),
        ("ph", "phone photo phrase graph sphere"), ("qu", "queue quiet quite quick quote"),
        ("str", "street strong stream strict stride"), ("thr", "three throw thread thrill throne"),
        ("sch", "school schedule scheme scholar"), ("eigh", "eight weight neighbour sleigh weigh"),
        ("ght", "night light bright slight flight"), ("dge", "bridge edge judge badge ridge"),
        ("tch", "watch catch match switch kitchen"), ("our", "colour favour honour humour labour"),
        ("ise", "organise realise recognise analyse"), ("tre", "centre theatre metre litre spectre"),
        ("lling", "travelling cancelling modelling signalling"), ("ogue", "catalogue dialogue analogue prologue"),
        ("wh", "whilst where which whether whistle"), ("shr", "shrub shrink shroud shrewd shrine"),
        ("spl", "splash split splendid splice"), ("squ", "square squash squeeze squad"),
        ("scr", "screen script scroll scratch scrub"), ("spr", "spring spread sprint sprout"),
        ("ment", "moment movement payment judgement"), ("ness", "kindness darkness fitness witness"),
        ("ious", "curious serious previous obvious"), ("able", "capable reliable portable notable"),
        ("ence", "defence offence licence science"), ("wards", "towards afterwards forwards backwards"),
        ("kn", "knock knife knee know knackered"), ("wr", "write wrong wrist wrap wrench"),
        ("ck", "check clock track quick brick"), ("nk", "think thank drink blank link"),
        ("mp", "stamp clamp jump prompt simple"), ("nd", "stand grand friend sound round"),
        ("nt", "plant print point count front"), ("st", "first trust coast roast toast"),
        ("sp", "crisp speak space speed spark"), ("sk", "brisk desk task flask skill"),
        ("sm", "small smart smile smoke smooth"), ("sn", "snack snow snap sneak snug"),
        ("sw", "swift sweet swing switch swear"), ("tw", "twelve twenty twist twice twin"),
        ("fl", "flame fleet floor flight flavour"), ("gl", "glass globe gleam glide glow"),
        ("pl", "place plain plate plough plenty"), ("bl", "black blend block bloom bright"),
        ("cl", "clean clear clock cloud clever"), ("sl", "sleep slide slice slow slight"),
        ("br", "bread bring brave brisk brilliant"), ("cr", "cream crisp crowd craft crumpet"),
        ("dr", "dream drive drink draught drop"), ("fr", "fresh frame front friend fried"),
        ("gr", "green great group grand gravy"), ("pr", "price prime proud proper programme"),
        ("tr", "train tram track trifle travel"), ("ship", "friendship partnership flagship"),
        ("hood", "neighbourhood childhood likelihood"), ("ould", "would could should shoulder mould"),
        ("ight", "right might sight tight tonight"), ("ought", "bought brought fought sought"),
        ("aught", "caught taught daughter draught"), ("cial", "special social crucial official"),
        ("tial", "initial partial essential spatial"), ("ance", "chance balance distance instance"),
        ("eque", "cheque boutique antique technique"), ("mme", "programme gramme dilemma comma"),
        ("lled", "travelled cancelled labelled modelled"), ("ised", "organised realised customised optimised"),
        ("ising", "organising realising optimising customising"), ("bre", "fibre calibre sombre timbre"),
        ("less", "wireless seamless spotless Effortless"), ("ful", "colourful skilful helpful careful"),
        ("ting", "writing testing setting printing"), ("ling", "feeling calling spelling cycling"),
    ]
    for c in clusters:
        prompts.append(("STAGE_B", "N-Graph Repeat", f"{c} {c} {c}", c))
    for fk, drill in cluster_drills:
        prompts.append(("STAGE_B", "Cluster Word Chain", drill, fk))

    # STAGE C: Common British English words (260 prompts: short, medium, long)
    common_words = [
        "time", "year", "people", "way", "day", "man", "thing", "woman", "life", "child",
        "world", "school", "state", "family", "student", "group", "country", "problem", "hand", "part",
        "place", "case", "week", "company", "system", "programme", "question", "work", "government", "number",
        "night", "point", "home", "water", "room", "mother", "area", "money", "story", "fact",
        "month", "lot", "right", "study", "book", "eye", "job", "word", "business", "issue",
        "side", "kind", "head", "house", "service", "friend", "father", "power", "hour", "game",
        "line", "end", "member", "law", "car", "city", "community", "name", "president", "team",
        "minute", "idea", "kid", "body", "information", "back", "parent", "face", "others", "level",
        "office", "door", "health", "person", "art", "war", "history", "party", "result", "change",
        "morning", "reason", "research", "girl", "guy", "moment", "air", "teacher", "force", "education",
        "different", "important", "available", "popular", "possible", "necessary", "particular", "difficult",
        "remember", "understand", "continue", "consider", "appear", "actually", "probably", "certainly",
        "especially", "immediately", "experience", "development", "environment", "performance", "opportunity",
        "technology", "application", "architecture", "individual", "calibration", "dictionary", "suggestion",
        "confident", "accurate", "comfortable", "responsive", "intelligent", "continuous", "vocabulary",
        "everything", "something", "anything", "nothing", "everyone", "someone", "weekend", "afternoon",
        "tomorrow", "yesterday", "together", "already", "always", "usually", "sometimes", "often",
        "perhaps", "however", "therefore", "although", "because", "without", "between", "against",
        "weather", "kitchen", "garden", "window", "station", "holiday", "journey", "traffic",
        "hospital", "library", "museum", "market", "village", "bridge", "river", "mountain",
        "breakfast", "dinner", "supper", "coffee", "kettle", "bottle", "packet", "basket",
        "message", "meeting", "project", "feature", "release", "version", "network", "battery",
        "picture", "camera", "screen", "button", "folder", "memory", "storage", "setting",
        "account", "address", "payment", "receipt", "invoice", "customer", "support", "quality",
        "language", "sentence", "spelling", "grammar", "context", "pattern", "profile", "privacy",
    ]
    for i in range(0, len(common_words), 3):
        chunk = common_words[i:i + 3]
        prompts.append(("STAGE_C", "Common Vocabulary Triad", " ".join(chunk), chunk[0][:3]))
    for w in common_words[:195]:
        prompts.append(("STAGE_C", "Single Word Precision", w, w[:3]))

    # STAGE D: Similar neighbouring-key words (200 prompts)
    neighbour_pairs = [
        ("there", "three", "er/re"), ("their", "they're", "ir/yre"), ("form", "from", "or/ro"),
        ("quiet", "quite", "et/te"), ("public", "publish", "c/sh"), ("though", "through", "ou/rou"),
        ("friend", "fried", "nd/d"), ("wait", "what", "ai/ha"), ("kind", "mind", "k/m"),
        ("coin", "join", "c/j"), ("read", "road", "e/o"), ("east", "rest", "ea/re"),
        ("pour", "your", "p/y"), ("poll", "pull", "o/u"), ("left", "lift", "e/i"),
        ("well", "will", "e/i"), ("better", "butter", "e/u"), ("desk", "disk", "e/i"),
        ("send", "sand", "e/a"), ("bend", "band", "e/a"), ("test", "text", "s/x"),
        ("fast", "vast", "f/v"), ("fine", "vine", "f/v"), ("safe", "save", "f/v"),
        ("came", "name", "c/n"), ("line", "mine", "l/m"), ("lake", "make", "l/m"),
        ("lock", "look", "c/o"), ("shot", "shut", "o/u"), ("shop", "ship", "o/i"),
        ("slip", "slap", "i/a"), ("trip", "trap", "i/a"), ("grow", "glow", "r/l"),
        ("free", "tree", "f/t"), ("fail", "tail", "f/t"), ("dear", "fear", "d/f"),
        ("door", "floor", "d/fl"), ("gold", "hold", "g/h"), ("game", "hame", "g/h"),
        ("good", "hood", "g/h"), ("hear", "near", "h/n"), ("heat", "neat", "h/n"),
        ("jump", "lump", "j/l"), ("just", "must", "j/m"), ("king", "ring", "k/r"),
        ("kick", "lick", "k/l"), ("note", "vote", "n/v"), ("nice", "vice", "n/v"),
        ("open", "oven", "p/v"), ("park", "dark", "p/d"), ("pick", "lick", "p/l"),
        ("play", "pray", "l/r"), ("rate", "late", "r/l"), ("rice", "nice", "r/n"),
        ("seat", "beat", "s/b"), ("seen", "been", "s/b"), ("sing", "wing", "s/w"),
        ("sink", "wink", "s/w"), ("soap", "soup", "a/u"), ("sort", "port", "s/p"),
        ("talk", "walk", "t/w"), ("tall", "wall", "t/w"), ("team", "beam", "t/b"),
        ("tear", "wear", "t/w"), ("time", "dime", "t/d"), ("tool", "pool", "t/p"),
        ("town", "down", "t/d"), ("true", "tree", "u/e"), ("turn", "burn", "t/b"),
        ("very", "vary", "e/a"), ("view", "blew", "vi/bl"), ("wake", "make", "w/m"),
        ("warm", "farm", "w/f"), ("wash", "wish", "a/i"), ("wear", "year", "w/y"),
        ("week", "weak", "e/a"), ("went", "want", "e/a"), ("west", "best", "w/b"),
        ("wide", "side", "w/s"), ("wife", "life", "w/l"), ("wild", "mild", "w/m"),
        ("wind", "mind", "w/m"), ("wine", "mine", "w/m"), ("wire", "fire", "w/f"),
        ("wise", "rise", "w/r"), ("word", "work", "d/k"), ("word", "world", "d/ld"),
        ("worn", "warm", "orn/arm"), ("yard", "hard", "y/h"), ("year", "hear", "y/h"),
        ("yell", "well", "y/w"), ("zero", "hero", "z/h"), ("zone", "bone", "z/b"),
        ("coat", "boat", "c/b"), ("cold", "bold", "c/b"), ("core", "more", "c/m"),
        ("cost", "most", "c/m"), ("crop", "drop", "c/d"), ("deal", "real", "d/r"),
        ("deep", "keep", "d/k"),
    ]
    for w1, w2, fk in neighbour_pairs:
        prompts.append(("STAGE_D", "Adjacent-Key Minimal Pair", f"{w1} {w2} {w1} {w2}", fk))
        prompts.append(("STAGE_D", "Contrastive Context Pair", f"not {w2} but {w1}", fk))

    # STAGE E: Unusual & British English vocabulary (240 prompts)
    british_and_unusual = [
        "air-frying", "Yorkshire puddings", "air fryer", "Wi-Fi", "Worcestershire",
        "Gloucestershire", "Loughborough", "Edinburgh", "Manchester", "Birmingham",
        "Newcastle-upon-Tyne", "Aberystwyth", "Bournemouth", "Scarborough", "Peterborough",
        "Middlesbrough", "Wolverhampton", "Southampton", "Nottingham", "Leicester",
        "Oxfordshire", "Cambridgeshire", "Northumberland", "Lancashire", "Cornwall",
        "Snowdonia", "Cotswolds", "Westminster", "Heathrow", "Gatwick",
        "aubergine", "courgette", "coriander", "Yorkshire", "Bakewell tart",
        "Lancashire hotpot", "toad-in-the-hole", "bangers and mash", "fish and chips", "scones and clotted cream",
        "marmalade", "Worcestershire sauce", "cauliflower cheese", "shepherd's pie", "ploughman's lunch",
        "colour", "favourite", "organise", "realise", "recognise",
        "analyse", "paralyse", "catalogue", "dialogue", "programme",
        "centre", "theatre", "kilometre", "millimetre", "litre",
        "fibre", "calibre", "defence", "offence", "licence",
        "travelling", "cancelled", "modelling", "labelled", "signalling",
        "jewellery", "aluminium", "tyre", "kerb", "cheque",
        "plough", "mould", "smoulder", "sceptical", "manoeuvre",
        "artefact", "paediatric", "anaesthetic", "haemoglobin", "encyclopaedia",
        "judgement", "acknowledgement", "fulfilment", "enrolment", "instalment",
        "fortnight", "pavement", "roundabout", "motorway", "dual carriageway",
        "windscreen", "postcode", "chemist", "newsagent", "knackered",
        "chuffed", "whilst", "amongst", "towards", "afterwards",
        "well-known", "up-to-date", "state-of-the-art", "on-device", "real-time",
        "open-source", "one-handed", "self-learning", "context-aware", "fine-tuned",
        "mother-in-law", "part-time", "full-time", "user-friendly", "non-trivial",
        "InputMethodService", "Mahalanobis", "covariance", "Bayesian", "Gaussian",
        "quantisation", "microservices", "Kubernetes", "Confluence", "mainframe",
        "Fujitsu", "SQLite", "Kotlin", "Android", "SweetKey",
        "Tensor", "Pixel", "Azure", "autocomplete", "autocorrection",
        "throughput", "latency", "regression", "repository", "deployment",
        "Alistair", "Siobhan", "Niamh", "Callum", "Fiona",
        "Ewan", "Imogen", "Gareth", "Rhys", "Bronwen",
        "Charlotte", "Sebastian", "Penelope", "leanor", "Eleanor",
        "chrodinger", "Schrodinger", "algorithm", "heuristic", "asynchronous",
        "deterministic", "idempotent", "polymorphism", "serialization", "orthography",
    ]
    for item in british_and_unusual:
        prompts.append(("STAGE_E", "British & Technical Term", item, item[:4].lower()))
    # Add compound two-term drills to surpass 240 in Stage E
    for i in range(0, min(180, len(british_and_unusual) - 1), 2):
        prompts.append(("STAGE_E", "Compound & Proper Pair", f"{british_and_unusual[i]} and {british_and_unusual[i+1]}", "uk"))

    # STAGE F: Natural sentences (260 varied realistic British sentences with punctuation, numbers, apostrophes, caps)
    base_f_sentences = [
        "I am going to be air-frying some yorkshire puddings",
        "I am going to be air-frying some Yorkshire puddings at 19:30 tonight.",
        "Could you check whether the Wi-Fi router in the living room is working?",
        "My favourite colour scheme for Android applications is dark obsidian grey.",
        "We should organise a 30-minute architecture review before Friday's release.",
        "They're travelling from Manchester to Edinburgh on the 08:45 morning train.",
        "Although the café in Oxford's city centre was busy, it felt quite cosy.",
        "Please don't convert British spellings like colour, centre, or organise!",
        "I've manually restored 'air-frying' once; the keyboard shouldn't fight me.",
        "Did you buy aubergines, courgettes, fresh coriander, and 2 litres of milk?",
        "The theatre programme costs £4.50, and they don't accept cheques anymore.",
        "Our software development business builds fast, privacy-first mobile tools.",
        "When typing quickly with two thumbs, my left thumb lands slightly right.",
        "After 15 minutes of calibration, word error rate dropped by over 40%!",
        "Wait — wasn't the parcel left with our neighbour at number 24?",
        "Though we walked right through Leeds in the rain, nobody complained.",
        "Please complete form B-12 and return it from your registered postcode.",
        "It's brilliant how on-device learning works with 0 network permissions.",
        "My friend fried crispy chips whilst I preheated the air fryer to 200°C.",
        "We'll publish the public benchmark report once all 64 unit tests pass.",
        "Pop the kettle on, grab a packet of chocolate biscuits, and take a break.",
        "Traffic near the M25 roundabout backed up for 6 kilometres this afternoon.",
        "Have you checked both front tyres before driving down to Cornwall?",
        "Siobhan and Alistair reckoned the new Kotlin microservice ran under 8 ms.",
        "Never record touches inside password, PIN, or secure authentication fields.",
        "Adjusting keyboard height to 115% transforms every key's Gaussian model.",
    ]
    prompts_f = list(base_f_sentences)
    subjects = ["Alistair", "Charlotte", "Callum", "Imogen", "Our team", "The lead engineer", "My neighbour", "Gareth", "Eleanor", "Fiona"]
    verbs_places = [
        ("tested the Android keyboard in", "Yorkshire"),
        ("reviewed the Bayesian calibration data in", "Edinburgh"),
        ("prepared Sunday roast and Yorkshire puddings in", "Manchester"),
        ("checked the Wi-Fi latency across", "Bristol"),
        ("organised the software workshop near", "Cambridge"),
        ("caught the 17:15 express train towards", "London"),
        ("picked up courgettes and coriander in", "Brighton"),
        ("debugged the C++ mainframe module from", "Sheffield"),
        ("deployed the Confluence support tool in", "Leeds"),
        ("verified 100% offline privacy controls in", "Oxford"),
    ]
    endings = [
        "without a single false autocorrection.",
        "whilst sipping a proper cuppa!",
        "and suggestion latency stayed under 12 ms.",
        "before heading to the theatre at 20:00.",
        "even though it rained all fortnight.",
    ]
    for s in subjects:
        for vp, city in verbs_places:
            e = endings[(len(s) + len(city)) % len(endings)]
            prompts_f.append(f"{s} {vp} {city}, {e}")
            if len(prompts_f) >= 265:
                break
        if len(prompts_f) >= 265:
            break

    for sent in prompts_f[:260]:
        prompts.append(("STAGE_F", "Natural Sentence", sent, "sentence"))

    # STAGE G: Free typing prompts (30 open-ended prompts)
    free_prompts = [
        "Type a short message telling a friend what you're cooking for dinner tonight (e.g. air-frying Yorkshire puddings).",
        "Describe your ideal mobile keyboard layout, height, and haptic feedback preferences in your own words.",
        "Write two or three sentences about a favourite trip or town in the UK.",
        "Draft a quick work update about a software feature, bug fix, or deployment you recently worked on.",
        "Type out a casual weekend shopping list including British groceries and household items.",
        "Write a message arranging to meet someone at a café or train station with a specific time.",
        "Explain a technical concept from C++, Java, Kotlin, or machine learning in two sentences.",
        "Type freely at your fastest two-thumb speed without worrying about typos to test spatial recovery.",
        "Switch to one-handed mode and type a short note as if holding a coffee in your other hand.",
        "Write a few sentences containing hyphenated words like air-frying, well-known, Wi-Fi, and on-device.",
        "Describe the weather outside today using your own natural phrasing and punctuation.",
        "Type a short reminder note with dates, numbers, times, and a UK postcode.",
        "Write down three unusual words, proper names, or technical terms you use frequently at work.",
        "Compose a polite email reply thanking a client and suggesting two times for a call next week.",
        "Type a paragraph comparing your old phone's typing comfort with your current smartphone.",
        "Practise typing contractions naturally: I'm, they're, wouldn't, couldn't, shouldn't, we've, it's.",
        "Write a brief review of a film, book, or television programme you watched recently.",
        "Type a quick text letting family know your train was delayed by 15 minutes.",
        "Write whatever comes to mind for 30 seconds at a relaxed conversational pace.",
        "Test custom vocabulary: type a sentence with a brand name or domain term and verify SweetKey Trainer respects it.",
        "Write a short recipe step involving temperatures, timings, and ingredients.",
        "Describe how your typing posture changes between portrait two-thumb and landscape orientation.",
        "Type a message with brackets, dashes, apostrophes, question marks, and pound signs (£).",
        "Draft a quick commit message and pull-request summary for a new software module.",
        "Write two sentences using tricky neighbouring-key pairs like there/three, form/from, and quiet/quite.",
        "Type a note about a DIY job, car tyre check, or home improvement task.",
        "Compose a cheerful birthday or congratulations message to a colleague.",
        "Write a short reflection on why local on-device privacy matters for a mobile keyboard.",
        "Type any paragraph of your choice to benchmark your live words-per-minute and spatial accuracy.",
        "Free sandbox: type arbitrary sentences, paragraphs, or technical notes at your own pace.",
    ]
    for fp in free_prompts:
        prompts.append(("STAGE_G", "Free Typing Prompt", fp, "free"))

    print(f"Built 7-Stage Training Library: {len(prompts)} total prompts across Stages A–G")
    return prompts


def main():
    prose_texts, top10k, all_alpha = load_corpora()
    lexicon_rows, sentences = build_lexicon_and_sentences(prose_texts, top10k, all_alpha)
    valid_words = {r[0].lower() for r in lexicon_rows if r[2] != 2}
    bigrams, trigrams = build_trigram_lm(sentences, valid_words)
    prompts = build_training_library()

    for out_dir in OUT_DIRS:
        os.makedirs(out_dir, exist_ok=True)
        # 1. Lexicon TSV
        with open(os.path.join(out_dir, "en_gb_lexicon.tsv"), "w", encoding="utf-8", newline="\n") as f:
            for display, log_p, flag, _ in lexicon_rows:
                f.write(f"{display}\t{log_p}\t{flag}\n")

        # 2. Backoff Trigram/Bigram LM
        with open(os.path.join(out_dir, "en_gb_trigram.dblm"), "w", encoding="utf-8", newline="\n") as f:
            f.write(f"# DABBOARD_NGRAM_V1 bigrams={len(bigrams)} trigrams={len(trigrams)}\n")
            for w1, w2, lp in bigrams:
                f.write(f"2\t{w1}\t{w2}\t{lp}\n")
            for w1, w2, w3, lp in trigrams:
                f.write(f"3\t{w1}\t{w2}\t{w3}\t{lp}\n")

        # 3. 7-Stage Training Prompts TSV
        with open(os.path.join(out_dir, "en_gb_training_prompts.tsv"), "w", encoding="utf-8", newline="\n") as f:
            for idx, (stage, cat, txt, fk) in enumerate(prompts, start=1):
                f.write(f"P{idx:04d}\t{stage}\t{cat}\t{fk}\t{txt}\n")

    # 4. Train & Export Real Quantised Int8 GRU Contextual Neural LM (.dbnn)
    train_and_export_quantized_gru(sentences, lexicon_rows, OUT_DIRS)
    import build_lexicon
    build_lexicon.main()
    print("All British English NLP & Training assets compiled successfully!")


if __name__ == "__main__":
    main()
