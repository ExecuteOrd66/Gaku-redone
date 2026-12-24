#!/usr/bin/env python3
"""Host-side tokenizer comparison: built-in parser vs Sudachi path, without a device.

Mirrors core/dictionary Dictionary.parseBuiltin (DP over JMdict + deinflect.dat) and SudachiParser (native merge rules
via the sudachi-compare CLI, JMdict compound join + lemma lookup + built-in fallback) closely enough to judge
segmentation quality. Usage:

  cargo build --release --bin sudachi-compare   (in native/sudachi-jni)
  python tools/compare_parsers.py <system_small.dic> [tools/tokenizer_sentences.txt]
"""
import os
import sqlite3
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, "core", "dictionary", "src", "main", "assets", "dict")
CLI = os.path.join(ROOT, "native", "sudachi-jni", "target", "release", "sudachi-compare" + (".exe" if os.name == "nt" else ""))


def is_kanji(c): return "一" <= c <= "鿿" or "㐀" <= c <= "䶿" or c == "々" or "豈" <= c <= "﫿"
def is_kana(c): return "ぁ" <= c <= "ゟ" or "゠" <= c <= "ヿ" or "ㇰ" <= c <= "ㇿ"
def is_jp(c): return is_kana(c) or is_kanji(c) or c == "ー"


class Deinflector:
    def __init__(self, path):
        reasons, rules = [], []
        with open(path, encoding="utf-8") as f:
            f.readline()
            for line in f:
                p = line.rstrip("\n").split("\t")
                if len(p) == 1: reasons.append(p[0].strip())
                elif len(p) == 4: rules.append((p[0].strip(), p[1].strip(), int(p[2]), reasons[int(p[3])]))
        groups = {}
        for r in rules: groups.setdefault(len(r[0]), []).append(r)
        self.groups = sorted(groups.items(), key=lambda kv: -kv[0])

    def deinflect(self, word):
        out = [[word, 0xFF, ""]]
        seen = {word: 0}
        i = 0
        while i < len(out):
            w, t, reason = out[i]
            for ln, rules in self.groups:
                if ln > len(w): continue
                tail = w[len(w) - ln:]
                for frm, to, typ, rs in rules:
                    if t & typ == 0 or tail != frm: continue
                    nw = w[:len(w) - ln] + to
                    if len(nw) <= 1: continue
                    if nw in seen:
                        out[seen[nw]][1] |= typ >> 8
                        continue
                    seen[nw] = len(out)
                    out.append([nw, typ >> 8, rs if not reason else f"{rs} « {reason}"])
            i += 1
        return out


def pos_matches(typ, pos):
    if typ == 0xFF: return True
    tags = pos.split(",")
    return ((typ & 1 and any(t in ("v1", "v1-s") for t in tags)) or (typ & 2 and any(t.startswith("v5") for t in tags))
            or (typ & 4 and any(t in ("adj-i", "adj-ix") for t in tags)) or (typ & 8 and "vk" in tags)
            or (typ & 16 and any(t.startswith("vs") for t in tags)))


class Dict:
    def __init__(self):
        self.db = sqlite3.connect(os.path.join(ASSETS, "gaku_dict.db"))
        self.de = Deinflector(os.path.join(ASSETS, "deinflect.dat"))
        self.cache, self.pos = {}, {}

    def lookup(self, terms):
        miss = [t for t in set(terms) if t not in self.cache]
        for i in range(0, len(miss), 400):
            chunk = miss[i:i + 400]
            found = {}
            q = f"SELECT f.text, f.entry_id, e.rank FROM form f JOIN entry e ON e.id=f.entry_id WHERE f.text IN ({','.join('?' * len(chunk))})"
            for text, eid, rank in self.db.execute(q, chunk):
                found.setdefault(text, {})[eid] = rank
            for t in chunk: self.cache[t] = list(found.get(t, {}).items())
        return {t: self.cache[t] for t in terms}

    def pos_of(self, eid):
        if eid not in self.pos:
            self.pos[eid] = ",".join(r[0] for r in self.db.execute("SELECT pos FROM sense WHERE entry_id=?", (eid,)))
        return self.pos[eid]

    def matches(self, surfaces):
        de = {s: self.de.deinflect(s) for s in surfaces}
        hits = self.lookup({d[0] for v in de.values() for d in v})
        out = {}
        for s, cands in de.items():
            ms = []
            for w, typ, reason in cands:
                ents = [e for e in hits[w] if typ == 0xFF or pos_matches(typ, self.pos_of(e[0]))]
                if ents: ms.append((s, w, min(r for _, r in ents), reason))
            out[s] = ms
        return out

    def parse_builtin(self, text, max_len=12):
        n = len(text)
        best = [float("-inf")] * (n + 1); back = [None] * (n + 1); best[0] = 0.0
        cand = [[] for _ in range(n)]
        for i in range(n):
            if not is_jp(text[i]): continue
            subs = []
            for l in range(1, min(max_len, n - i) + 1):
                s = text[i:i + l]
                if not all(is_jp(c) for c in s): break
                subs.append(s)
            hits = self.matches(subs)
            cand[i] = [hits[s][0] for s in subs if hits[s]]
        for i in range(n):
            if best[i] == float("-inf"): continue
            if best[i] > best[i + 1]: best[i + 1] = best[i]; back[i + 1] = (i, None)
            for m in cand[i]:
                ln = len(m[0])
                sc = best[i] + ln * ln + (0.6 if m[2] < 1000 else 0) + (0.1 if not m[3] else 0)
                if sc > best[i + ln]: best[i + ln] = sc; back[i + ln] = (i, m)
        words, j = [], n
        while j > 0:
            i, m = back[j] or (j - 1, None)
            if m: words.append((m[0], m[1]))
            elif not text[i].isspace(): words.append((text[i:j], ""))
            j = i
        return words[::-1]

    def parse_sudachi(self, encoded, text):
        toks = []
        for rec in encoded.split("\x1e"):
            f = rec.split("\x1f")
            if len(f) < 11: continue
            toks.append(dict(surface=f[0].replace("\\n", "\n"), b=int(f[1]), e=int(f[2]), lemma=f[3], norm=f[6],
                             pos0=f[7].split(",")[0], parts=f[8].split("|"), merge=f[9]))
        toks = self.join_compounds(toks)

        def cands(t):
            c = ([t["lemma"][:-2]] if t["merge"] == "suru" else []) + [t["lemma"], t["surface"], t["norm"]]
            return [x for i, x in enumerate(c) if x and x not in c[:i]]
        hits = self.lookup({c for t in toks for c in cands(t)})
        words = []
        for t in toks:
            s = t["surface"]
            if not s.strip(): continue
            if not any(is_jp(c) for c in s): words.append((s, "")); continue
            term = next((c for c in cands(t) if hits.get(c)), None)
            if term: words.append((s, term)); continue
            if len(t["parts"]) > 1: words.extend(self.parse_builtin(s)); continue
            m = self.matches([s])[s]
            words.append((s, m[0][1] if m else ""))
        return words

    def join_compounds(self, toks):
        def nominal(t): return t["merge"] == "" and t["pos0"] in ("名詞", "接頭辞", "接尾辞") and all(is_jp(c) for c in t["surface"])
        cands = set()
        for i in range(len(toks)):
            s = ""
            for j in range(i, min(i + 4, len(toks))):
                if not nominal(toks[j]) or (j > i and toks[j - 1]["e"] != toks[j]["b"]): break
                s += toks[j]["surface"]
                if j > i: cands.add(s)
        known = {k for k, v in self.lookup(cands).items() if v}
        out, i = [], 0
        while i < len(toks):
            best = -1
            if nominal(toks[i]) and toks[i]["pos0"] != "接尾辞":
                s = toks[i]["surface"]
                for j in range(i + 1, min(i + 4, len(toks))):
                    if not nominal(toks[j]) or toks[j - 1]["e"] != toks[j]["b"]: break
                    s += toks[j]["surface"]
                    if s in known and toks[j]["pos0"] != "接頭辞": best = j
            if best < 0: out.append(toks[i]); i += 1; continue
            run = toks[i:best + 1]
            s = "".join(t["surface"] for t in run)
            out.append(dict(surface=s, b=run[0]["b"], e=run[-1]["e"], lemma=s, norm="", pos0="名詞",
                            parts=[p for t in run for p in t["parts"]], merge="compound"))
            i = best + 1
        return out


def fmt(words): return " │ ".join(f"{s}〈{l}〉" if l and l != s else s for s, l in words)


def main():
    dic = sys.argv[1]
    path = sys.argv[2] if len(sys.argv) > 2 else os.path.join(ROOT, "tools", "tokenizer_sentences.txt")
    sentences = [l.strip() for l in open(path, encoding="utf-8") if l.strip()]
    t0 = time.perf_counter()
    enc = subprocess.run([CLI, dic, "--encoded"], input="\n".join(sentences), capture_output=True, text=True, encoding="utf-8", check=True)
    native_ms = (time.perf_counter() - t0) * 1000
    d = Dict()
    tb = ts = 0.0
    for s, line in zip(sentences, enc.stdout.split("\n")):
        a = time.perf_counter(); b = d.parse_builtin(s); tb += time.perf_counter() - a
        a = time.perf_counter(); su = d.parse_sudachi(line, s); ts += time.perf_counter() - a
        print(s)
        print("  built-in:", fmt(b))
        print("  sudachi :", fmt(su))
    print(f"\n(Python timings, not device-representative) built-in {tb * 1000:.0f} ms, sudachi mapping {ts * 1000:.0f} ms, "
          f"native tokenize+merge incl. process start + dict load {native_ms:.0f} ms")


if __name__ == "__main__":
    main()
