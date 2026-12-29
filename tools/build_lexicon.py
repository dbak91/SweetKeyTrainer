#!/usr/bin/env python3
"""Rebuilds only en_gb_lexicon.tsv.

Membership comes from SCOWL (English + British lists), frequency from a
blend of web rank, corpus counts and SCOWL tiers, plus the curated en-GB vocabulary.
"""

import glob
import math
import os
import re
import tarfile
import urllib.request
from collections import Counter

from build_british_nlp_assets import (
    CACHE_DIR, CURATED_UK_AND_TECH, MODERN_UK_CONVERSATIONAL_SENTENCES, OUT_DIRS, TOKEN_RE, UK_US_PAIRS,
)

SCOWL_URL = "https://downloads.sourceforge.net/project/wordlist/SCOWL/2020.12.07/scowl-2020.12.07.tar.gz"
SCOWL_DIR = os.path.join(CACHE_DIR, "scowl-2020.12.07", "final")

# Pairs where the "US" spelling is also a valid British word with another or accepted meaning.
DUAL_USE = {"checkbook", "meter", "meters", "license", "licenses", "dialog", "analog", "program", "programs",
            "tire", "tires", "curb", "draft", "encyclopedia", "medieval", "judgment"}
PLAIN_LOWER = {"northern", "bath", "pixel", "azure", "confluence"}

EVERYDAY = (
    "tv pc dvd url pdf usb app apps blog blogs email emails online offline website websites smartphone laptop "
    "wifi lol btw tbh gonna wanna yeah yep nope okay ok thanks cheers tech admin config text texting "
    "nah hmm oops selfie emoji podcast vlog broadband login logout username password browser download "
    "downloads upload uploads screenshot playlist voicemail inbox"
).split()

CASUAL_UK = (
    "soz innit bruv matey nowt summat owt ta aye ta-ra alreet babby alrighty cheeky lush minging "
    "mingin bevvy bevvies skint chuffed gobsmacked bloke lass lad mard sarnie cuppa quid gutted "
    "probs defo tho rn omg idk idc irl tbh ngl hahaha haha lmao hehe xx meh kinda sorta "
    "dunno gotta lemme gimme"
).split()

CAPITALISED = (
    "Monday Tuesday Wednesday Thursday Friday Saturday Sunday January February March April June July August "
    "September October November December Christmas Easter Facebook Microsoft Samsung Sony Nokia Bluetooth "
    "WhatsApp Instagram YouTube Netflix Amazon PayPal iPhone iPad iOS Tesco Sainsbury's Asda Boots "
    "France French Germany German Spain Spanish Italy Italian Europe European "
    "America American Australia Australian Canada Canadian India Indian Chinese Japan Japanese "
    "Irish Mr Mrs Ms Dr Xbox PlayStation Wikipedia"
).split()


def ensure_scowl():
    if os.path.isdir(SCOWL_DIR):
        return
    os.makedirs(CACHE_DIR, exist_ok=True)
    archive = os.path.join(CACHE_DIR, "scowl.tar.gz")
    if not os.path.exists(archive):
        urllib.request.urlretrieve(SCOWL_URL, archive)
    os.makedirs(SCOWL_DIR, exist_ok=True)
    with tarfile.open(archive) as tar:
        for m in tar:
            name = os.path.basename(m.name)
            if m.isfile() and "/final/" in m.name and "/speller/" not in m.name:
                with open(os.path.join(SCOWL_DIR, name), "wb") as out:
                    out.write(tar.extractfile(m).read())


def scowl(kinds, max_level=70):
    out = {}
    for kind in kinds:
        for path in glob.glob(os.path.join(SCOWL_DIR, kind + ".*")):
            level = int(path.rsplit(".", 1)[1])
            if level > max_level:
                continue
            with open(path, encoding="latin1") as f:
                for line in f:
                    w = line.strip()
                    if re.fullmatch(r"[A-Za-z]+(?:'[A-Za-z]+)?", w):
                        lw = w.lower()
                        if lw not in out or level < out[lw][0]:
                            out[lw] = (level, w)
    return out


def zipf(rank):
    return -math.log(rank + 12.0) - 1.2


def corpus_counts(us_to_uk):
    counts = Counter()
    for path in glob.glob(os.path.join(CACHE_DIR, "*_uk.txt")):
        with open(path, encoding="utf8", errors="ignore") as f:
            text = f.read()
        start = text.find("*** START OF")
        end = text.find("*** END OF")
        text = text[max(start, 0):end if end > 0 else len(text)]
        for t in TOKEN_RE.findall(text):
            lw = t.lower()
            counts[us_to_uk.get(lw, lw)] += 1
    return counts


def main():
    ensure_scowl()
    pairs = [(uk.lower(), us.lower()) for uk, us in UK_US_PAIRS if "placeholder" not in uk and us not in DUAL_USE]
    us_to_uk = {us: uk for uk, us in pairs}
    uk_words = {uk.lower() for uk, _ in UK_US_PAIRS if "placeholder" not in uk}

    words = scowl(["english-words", "british-words"])
    uppers = scowl(["english-upper", "british-upper"], 50)
    contractions = scowl(["english-contractions", "british-contractions"], 35)
    abbrevs = scowl(["english-abbreviations", "british-abbreviations"], 50)
    names = scowl(["english-proper-names"], 50)

    with open(os.path.join(CACHE_DIR, "top10k.txt"), encoding="utf8") as f:
        web = [w.strip().lower() for w in f if w.strip()]
    web_rank = {}
    for i, w in enumerate(web):
        web_rank.setdefault(us_to_uk.get(w, w), i + 1)

    corpus = corpus_counts(us_to_uk)
    corpus_rank = {w: i + 1 for i, (w, _) in enumerate(corpus.most_common())}

    tier = {10: -9.6, 20: -10.8, 35: -12.4, 40: -13.0, 50: -13.6, 55: -14.0, 60: -14.2, 70: -14.5}
    lex = {}

    def score(w, level):
        base = tier.get(level, -14.5)
        r = web_rank.get(w)
        c = corpus.get(w, 0)
        cr = corpus_rank[w] if c >= 1 else 30000
        s = base
        if r is not None:
            # The web list over-represents page furniture, so average it with prose rank.
            blended = math.sqrt(r * (cr + 150))
            s = max(base, zipf(blended) + 0.4)
        elif c >= 1:
            s = max(base, zipf(cr * 2.0 + 800))
        elif level <= 20:
            s = base + (0.4 if len(w) <= 6 else 0.0)
        if len(w) == 2 and level > 20:
            s -= 1.2
        if len(w) == 3 and level >= 35:
            s -= 0.6
        return s

    for w, (level, form) in words.items():
        if "'" in w or len(w) < 2 or form not in (w, "OK") or w in ("re", "de", "em", "cs", "mu", "ms"):
            continue
        if len(w) <= 2 and level > 20 and w not in web_rank:
            continue
        if len(w) == 3 and level > 35 and w not in web_rank and corpus.get(w, 0) < 2:
            continue
        attested = w in web_rank or corpus.get(w, 0) >= 2
        if level <= 35 or (level <= 70 and attested):
            lex[w] = (w, score(w, level))

    # Inflected forms inherit some likelihood from a frequent stem.
    snapshot = {w: s for w, (_, s) in lex.items()}
    for w, (form, s) in list(lex.items()):
        if w in web_rank or words.get(w, (99, ""))[0] > 35:
            continue
        cands = []
        if w.endswith("ies") or w.endswith("ied"):
            cands.append(w[:-3] + "y")
        elif w.endswith("s") and not w.endswith("ss"):
            cands.append(w[:-1])
        if w.endswith("ed"):
            cands += [w[:-2], w[:-1]]
        if w.endswith("ing"):
            cands += [w[:-3], w[:-3] + "e"]
        if w.endswith("ly"):
            cands.append(w[:-2])
        for cand in cands:
            if len(cand) >= 4 and cand in snapshot and (words[cand][0] == words[w][0] or corpus.get(w, 0)):
                s = max(s, snapshot.get(cand, -99) - 2.0)
        lex[w] = (form, s)

    for w, (level, form) in uppers.items():
        if "'" in w or len(w) < 3 or w in lex:
            continue
        if level <= 35 or (level <= 50 and (w in web_rank or corpus.get(w, 0) >= 3)):
            lex[w] = (w, score(w, max(level, 20)) - 0.4)

    for w, r in web_rank.items():
        if w in lex or len(w) < 3 or w in us_to_uk:
            continue
        if w in names and r <= 8000:
            lex[w] = (w, zipf(r) - 1.0)
        elif w in abbrevs and r <= 4000 and len(w) >= 3:
            lex[w] = (w, zipf(r) - 1.5)

    for w in names:
        if "'" not in w and len(w) >= 3 and corpus.get(w, 0) >= 5 and w not in lex:
            lex[w] = (w, min(zipf(corpus_rank[w] + 500), -10.0))

    for w, (level, form) in contractions.items():
        stem = w.split("'")[0].rstrip("n") if w.endswith("n't") else w.split("'")[0]
        prior = lex.get(stem, lex.get(w.split("'")[0], (w, -10.0)))[1]
        lex[w] = ("I" + w[1:] if w.startswith("i'") else w, max(-12.0, prior - 2.5))

    for s in MODERN_UK_CONVERSATIONAL_SENTENCES:
        for t in TOKEN_RE.findall(s):
            lw = t.lower()
            if len(lw) >= 2 and lw not in lex:
                lex[lw] = (lw, -10.5)

    for w in ("hello hi hey thanks thank sorry please tomorrow today tonight see soon sure maybe "
              "week weekend guess hope need sounds happy birthday message phone").split():
        if w in lex:
            lex[w] = (lex[w][0], max(lex[w][1], -8.0))

    for w in EVERYDAY:
        prev = lex.get(w, (w, -99))[1]
        lex[w] = (w, max(prev, -10.0))

    for w in CASUAL_UK:
        if w not in lex or lex[w][1] < -11.2:
            lex[w] = (w, -11.2)

    for form in CAPITALISED:
        lw = form.lower()
        common = words.get(lw, (99, ""))[0] <= 20
        prev = lex.get(lw, (lw, -10.5))[1]
        lex[lw] = (lw if common and not lw.endswith("day") else form, max(prev, -10.8))

    for form, boost in CURATED_UK_AND_TECH:
        form = form.strip()
        lw = form.lower()
        lifted = -11.6 + 1.6 * math.log(boost / 500.0)
        prev = lex.get(lw, (lw, -99))[1]
        lex[lw] = (lw if lw in PLAIN_LOWER else form, max(prev, lifted))

    for uk in uk_words:
        prev = lex.get(uk, (uk, -99))[1]
        lex[uk] = (uk, max(prev, -12.0))

    lex["i"] = ("I", zipf(web_rank.get("i", 20)))
    lex["a"] = ("a", zipf(web_rank.get("a", 5)))

    flags = {w: 0 for w in lex}
    curated_hyphens = {f.strip().lower() for f, _ in CURATED_UK_AND_TECH if "-" in f}
    for w in uk_words | curated_hyphens | {"yorkshire", "puddings", "aubergine", "courgette", "coriander",
                                          "fortnight", "whilst", "amongst"}:
        if w in lex:
            flags[w] = 1
    for uk, us in pairs:
        lex[us] = (us, -13.5)
        flags[us] = 2

    rows = sorted(lex.items(), key=lambda kv: -kv[1][1])
    for out_dir in OUT_DIRS:
        with open(os.path.join(out_dir, "en_gb_lexicon.tsv"), "w", encoding="utf-8", newline="\n") as f:
            f.write("# Word lists Copyright 2000-2018 by Kevin Atkinson (SCOWL)\n")
            for lw, (form, s) in rows:
                f.write(f"{form}\t{s:.4f}\t{flags[lw]}\n")
    print(f"Wrote {len(rows)} lexicon entries")


if __name__ == "__main__":
    main()
