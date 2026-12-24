#!/usr/bin/env python3
"""Build gaku_dict.db from JMdict_e.gz + kanjidic2.xml.gz + Kanjium accents.txt.

Usage: python tools/build_dict.py <srcdir> <out.db>
Sources:
  http://ftp.edrdg.org/pub/Nihongo/JMdict_e.gz            (EDRDG licence, CC BY-SA 4.0)
  http://www.edrdg.org/kanjidic/kanjidic2.xml.gz          (EDRDG licence, CC BY-SA 4.0)
  https://github.com/mifunetoshiro/kanjium accents.txt    (CC BY-SA 4.0)
"""
import gzip
import os
import re
import sqlite3
import sys
import xml.etree.ElementTree as ET

SEP = "␞"  # record separator used inside text columns


def pri_rank(pris):
    best = 1000
    for p in pris:
        if p.startswith("nf"):
            best = min(best, int(p[2:]))
        else:
            best = min(best, {"news1": 60, "ichi1": 62, "spec1": 64, "gai1": 66,
                              "news2": 80, "ichi2": 82, "spec2": 84, "gai2": 86}.get(p, 1000))
    return best


def load_jmdict_xml(path):
    raw = gzip.open(path, "rb").read().decode("utf-8")
    head, body = raw.split("]>", 1)
    # keep entity *codes* (e.g. "v5k") instead of their English expansions
    body = re.sub(r"&([A-Za-z0-9][\w\-]*);", lambda m: m.group(0) if m.group(1) in ("lt", "gt", "amp", "quot", "apos") else m.group(1), body)
    return ET.fromstring(body)


def build(src, out):
    if os.path.exists(out):
        os.remove(out)
    db = sqlite3.connect(out)
    c = db.cursor()
    c.executescript("""
    PRAGMA page_size=4096;
    CREATE TABLE entry(id INTEGER PRIMARY KEY, seq INTEGER, rank INTEGER, common INTEGER);
    CREATE TABLE form(entry_id INTEGER, text TEXT, kana INTEGER, idx INTEGER, rank INTEGER);
    CREATE TABLE sense(entry_id INTEGER, idx INTEGER, pos TEXT, gloss TEXT, misc TEXT, info TEXT, stagk TEXT, stagr TEXT);
    CREATE TABLE reading_restr(entry_id INTEGER, reading TEXT, kanji TEXT);
    CREATE TABLE pitch(expression TEXT, reading TEXT, accents TEXT);
    CREATE TABLE kanji(literal TEXT PRIMARY KEY, onyomi TEXT, kunyomi TEXT, nanori TEXT, meanings TEXT,
                       strokes INTEGER, grade INTEGER, jlpt INTEGER, freq INTEGER, radical INTEGER);
    CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
    """)

    root = load_jmdict_xml(os.path.join(src, "JMdict_e.gz"))
    n = 0
    for e in root.iter("entry"):
        n += 1
        eid = n
        seq = int(e.findtext("ent_seq"))
        ranks = []
        forms = []
        for i, k in enumerate(e.findall("k_ele")):
            pris = [p.text for p in k.findall("ke_pri")]
            r = pri_rank(pris)
            ranks.append(r)
            forms.append((eid, k.findtext("keb"), 0, i, r))
        for i, rr in enumerate(e.findall("r_ele")):
            pris = [p.text for p in rr.findall("re_pri")]
            r = pri_rank(pris)
            ranks.append(r)
            reb = rr.findtext("reb")
            forms.append((eid, reb, 1, i, r))
            if rr.find("re_nokanji") is not None:
                c.execute("INSERT INTO reading_restr VALUES(?,?,?)", (eid, reb, ""))
            for rs in rr.findall("re_restr"):
                c.execute("INSERT INTO reading_restr VALUES(?,?,?)", (eid, reb, rs.text))
        rank = min(ranks) if ranks else 1000
        c.execute("INSERT INTO entry VALUES(?,?,?,?)", (eid, seq, rank, 1 if rank < 1000 else 0))
        c.executemany("INSERT INTO form VALUES(?,?,?,?,?)", forms)
        last_pos = ""
        for si, s in enumerate(e.findall("sense")):
            pos = ",".join(p.text for p in s.findall("pos")) or last_pos
            last_pos = pos
            gloss = SEP.join(g.text for g in s.findall("gloss") if g.text)
            misc = ",".join(m.text for m in s.findall("misc"))
            info = "; ".join(m.text for m in s.findall("s_inf") if m.text)
            stagk = ",".join(m.text for m in s.findall("stagk"))
            stagr = ",".join(m.text for m in s.findall("stagr"))
            c.execute("INSERT INTO sense VALUES(?,?,?,?,?,?,?,?)", (eid, si, pos, gloss, misc, info, stagk, stagr))
    print("entries", n)

    # Pitch accents (Kanjium): expression \t reading \t accents (comma separated, may include (pos) hints)
    with open(os.path.join(src, "accents.txt"), encoding="utf-8") as f:
        rows = []
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) < 3:
                continue
            expr, reading, acc = parts[0], parts[1] or parts[0], parts[2]
            acc = re.sub(r"\([^)]*\)", "", acc)
            rows.append((expr, reading, acc))
        c.executemany("INSERT INTO pitch VALUES(?,?,?)", rows)
    print("pitch", len(rows))

    kd = ET.fromstring(gzip.open(os.path.join(src, "kanjidic2.xml.gz"), "rb").read().decode("utf-8").split("]>", 1)[1])
    k = 0
    for ch in kd.iter("character"):
        lit = ch.findtext("literal")
        misc = ch.find("misc")
        rm = ch.find("reading_meaning")
        on, kun, mean, nanori = [], [], [], []
        if rm is not None:
            for g in rm.findall("rmgroup"):
                for r in g.findall("reading"):
                    if r.get("r_type") == "ja_on":
                        on.append(r.text)
                    elif r.get("r_type") == "ja_kun":
                        kun.append(r.text)
                for m in g.findall("meaning"):
                    if m.get("m_lang") in (None, "en"):
                        mean.append(m.text)
            nanori = [x.text for x in rm.findall("nanori")]
        rad = None
        for rv in ch.findall("radical/rad_value"):
            if rv.get("rad_type") == "classical":
                rad = int(rv.text)

        def ival(path):
            v = misc.findtext(path) if misc is not None else None
            return int(v) if v else None
        c.execute("INSERT OR REPLACE INTO kanji VALUES(?,?,?,?,?,?,?,?,?,?)",
                  (lit, "、".join(on), "、".join(kun), "、".join(nanori), SEP.join(mean),
                   ival("stroke_count"), ival("grade"), ival("jlpt"), ival("freq"), rad))
        k += 1
    print("kanji", k)

    c.executescript("""
    CREATE INDEX form_text ON form(text);
    CREATE INDEX form_entry ON form(entry_id);
    CREATE INDEX sense_entry ON sense(entry_id);
    CREATE INDEX rr_entry ON reading_restr(entry_id);
    CREATE INDEX pitch_expr ON pitch(expression);
    """)
    c.execute("INSERT INTO meta VALUES('version', '1')")
    c.execute("INSERT INTO meta VALUES('separator', ?)", (SEP,))
    db.commit()
    c.execute("VACUUM")
    db.close()
    print("size", os.path.getsize(out))


if __name__ == "__main__":
    build(sys.argv[1], sys.argv[2])
