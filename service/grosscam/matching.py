"""Match text read from labels (or dictated) against the study's list of Glint sample IDs."""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Literal

from rapidfuzz import fuzz

# Most trusted first. Barcodes are exact; Glint-printed slides/cassettes are standardised;
# client containers vary; dictation is a human fallback.
SOURCE_TRUST = ["barcode", "slide", "cassette", "dictated", "container"]

Status = Literal["matched", "fuzzy", "ambiguous", "conflict", "unmatched"]

_SEP = re.compile(r"[\s_\-/.:|,;]+")
_SPOKEN = {
    "dash": "-", "hyphen": "-", "minus": "-", "underscore": "_", "slash": "/", "dot": ".", "point": ".",
}


def normalize(text: str) -> str:
    """Upper-case, unify separators to '-', drop Epredia print control chars ($ !@)."""
    t = text.upper().replace("$", " ").replace("!@", " ").replace("!", " ").replace("@", " ")
    t = _SEP.sub("-", t)
    return t.strip("-")


# Characters OCR / handwriting commonly confuse. Folding both sides catches e.g. 5B vs 58.
_FOLD = str.maketrans({"O": "0", "Q": "0", "D": "0", "I": "1", "L": "1", "|": "1", "S": "5", "B": "8", "Z": "2", "G": "6"})


def fold(norm: str) -> str:
    return norm.translate(_FOLD)


def normalize_spoken(text: str) -> str:
    words = [_SPOKEN.get(w.lower(), w) for w in text.split()]
    return normalize(" ".join(words))


@dataclass
class SampleEntry:
    sample_id: str
    aliases: list[str] = field(default_factory=list)

    def keys(self) -> list[str]:
        return [k for k in {normalize(self.sample_id), *(normalize(a) for a in self.aliases)} if k]


@dataclass
class Candidate:
    sample_id: str
    source: str
    score: float  # 100 = exact containment
    read_text: str


@dataclass
class MatchResult:
    status: Status
    sample_id: str = ""
    source: str = ""
    score: float = 0.0
    alternatives: list[str] = field(default_factory=list)
    detail: str = ""


def _best_for_text(text: str, source: str, entries: list[SampleEntry], fuzzy_min: float) -> list[Candidate]:
    norm = normalize_spoken(text) if source == "dictated" else normalize(text)
    if not norm:
        return []
    padded = f"-{norm}-"
    folded = fold(padded)
    exact: list[tuple[int, Candidate]] = []
    fuzzy_hits: list[Candidate] = []
    for e in entries:
        for k in e.keys():
            if f"-{k}-" in padded:
                exact.append((len(k), Candidate(e.sample_id, source, 100.0, text)))
                break
        else:
            if any(len(k) >= 4 and f"-{fold(k)}-" in folded for k in e.keys()):
                fuzzy_hits.append(Candidate(e.sample_id, source, 95.0, text))
                continue
            best = max((fuzz.partial_ratio(k, norm) if len(k) <= len(norm) else fuzz.ratio(k, norm)) for k in e.keys())
            if best >= fuzzy_min:
                fuzzy_hits.append(Candidate(e.sample_id, source, float(best), text))
    if exact:
        longest = max(n for n, _ in exact)  # prefer 'G1-58-L' over a shorter key that also fits
        return [c for n, c in exact if n == longest]
    return sorted(fuzzy_hits, key=lambda c: -c.score)


def match_sample(
    reads: dict[str, list[str]],
    entries: list[SampleEntry],
    fuzzy_min: float = 88.0,
    fuzzy_margin: float = 4.0,
) -> MatchResult:
    """`reads` maps source ('barcode', 'slide', ...) to the texts read from that source."""
    if not entries:
        return MatchResult("unmatched", detail="no sample list loaded for this project")

    exact_by_source: dict[str, set[str]] = {}
    fuzzy: list[Candidate] = []
    for source in SOURCE_TRUST:
        for text in reads.get(source, []):
            for c in _best_for_text(text, source, entries, fuzzy_min):
                if c.score == 100.0:
                    exact_by_source.setdefault(source, set()).add(c.sample_id)
                else:
                    fuzzy.append(c)

    all_exact = set().union(*exact_by_source.values()) if exact_by_source else set()
    if all_exact:
        for source in SOURCE_TRUST:
            ids = exact_by_source.get(source)
            if not ids:
                continue
            if len(ids) > 1:
                return MatchResult("ambiguous", source=source, alternatives=sorted(ids),
                                   detail=f"{source} text matches several IDs")
            (sid,) = ids
            others = sorted(all_exact - {sid})
            if others:
                return MatchResult("conflict", sid, source, 100.0, others,
                                   detail=f"{source} says {sid}; other labels say {', '.join(others)}")
            return MatchResult("matched", sid, source, 100.0)

    if fuzzy:
        fuzzy.sort(key=lambda c: (-c.score, SOURCE_TRUST.index(c.source)))
        top = fuzzy[0]
        rivals = [c for c in fuzzy if c.sample_id != top.sample_id]
        if rivals and top.score - rivals[0].score < fuzzy_margin:
            alts = sorted({top.sample_id, *(c.sample_id for c in rivals if top.score - c.score < fuzzy_margin)})
            return MatchResult("ambiguous", source=top.source, score=top.score, alternatives=alts,
                               detail="close fuzzy matches")
        return MatchResult("fuzzy", top.sample_id, top.source, top.score,
                           detail=f"read '{top.read_text}' (similarity {top.score:.0f})")

    return MatchResult("unmatched", detail="no label text matched the sample list")
