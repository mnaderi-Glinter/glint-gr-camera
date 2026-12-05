from grosscam.matching import SampleEntry, match_sample, normalize

ENTRIES = [
    SampleEntry("26-436_G1-58_L", ["G1-58_L", "58"]),
    SampleEntry("26-436_G1-55_L", ["G1-55_L", "55"]),
    SampleEntry("26-436_G2-61_L", ["G2-61_L", "61"]),
    SampleEntry("26-341_HE_105514_LNG", ["105514", "1193047B"]),
]


def test_normalize_epredia_string():
    assert normalize("$26-436 TYR!@G1-58_L") == "26-436-TYR-G1-58-L"


def test_cassette_exact():
    r = match_sample({"cassette": ["26-436 TYR | G1-58_L"]}, ENTRIES)
    assert (r.status, r.sample_id, r.source) == ("matched", "26-436_G1-58_L", "cassette")


def test_barcode_beats_container():
    r = match_sample({"barcode": ["26-341_HE_105514_LNG"], "container": ["Case 105514 lung"]}, ENTRIES)
    assert r.status == "matched" and r.source == "barcode"


def test_conflict_between_labels():
    r = match_sample({"cassette": ["G1-58_L"], "container": ["G2-61 L"]}, ENTRIES)
    assert r.status == "conflict" and r.sample_id == "26-436_G1-58_L" and r.alternatives == ["26-436_G2-61_L"]


def test_handwriting_fuzzy():
    r = match_sample({"container": ["G1-5B_L"]}, ENTRIES)  # 8 misread as B
    assert r.status in ("fuzzy", "ambiguous")
    assert "26-436_G1-58_L" in ([r.sample_id] + r.alternatives)


def test_short_alias_not_inside_longer_number():
    r = match_sample({"container": ["animal 558"]}, ENTRIES)
    assert r.status != "matched"


def test_dictated_spoken_form():
    r = match_sample({"dictated": ["G1 dash 58 underscore L"]}, ENTRIES)
    assert r.status == "matched" and r.sample_id == "26-436_G1-58_L"


def test_unmatched_and_empty_list():
    assert match_sample({"container": ["xyz"]}, ENTRIES).status == "unmatched"
    assert match_sample({"cassette": ["G1-58_L"]}, []).status == "unmatched"
