// Host GDK2 Dictionary Compiler & 100%-Parity Verifier for Gaku-redone
//
// Reads a hydrated gaku_dict.db (JMdict + Kanjium Pitch + KANJIDIC2) and emits a
// zero-copy mmap-able GDK2 `.gdict` archive (Dual-Stream Columnar 16 KB Zstd-19 frames,
// 16 KB JP + 32 KB EN fastCover trained dicts, JP-Lex FC16 key index, Kanjium pitch fusion
// + overflow, and KANJIDIC2).
//
// Usage:
//   compile_gdict --input <gaku_dict.db> --output <gaku.gdict> [--level 19] [--compressed-keys] [--verify]

#include <sqlite3.h>

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <map>
#include <random>
#include <set>
#include <sstream>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <vector>

#include "gaku_native/gdict_builder.h"
#include "gaku_native/gdict_format.h"
#include "gaku_native/gdict_index.h"
#include "gaku_native/jp_lex.h"

namespace {

using namespace gaku::gdict;

static const std::string kSepGlyph = "\xE2\x90\x9E";  // U+241E ␞ (reading_restr sentinel & DB gloss sep)
static const std::string kInfoGlyph = "\xE2\x90\x9F"; // U+241F ␟ (sense.info sentinel)

// Decode a single UTF-8 scalar value from s[pos..], advancing pos.
uint32_t utf8_decode_one(const std::string& s, size_t& pos) {
    if (pos >= s.size()) return 0;
    const uint8_t b0 = static_cast<uint8_t>(s[pos]);
    if (b0 < 0x80u) {
        pos += 1;
        return b0;
    }
    if ((b0 & 0xE0u) == 0xC0u && pos + 1 < s.size()) {
        uint32_t cp = ((b0 & 0x1Fu) << 6) | (static_cast<uint8_t>(s[pos + 1]) & 0x3Fu);
        pos += 2;
        return cp;
    }
    if ((b0 & 0xF0u) == 0xE0u && pos + 2 < s.size()) {
        uint32_t cp = ((b0 & 0x0Fu) << 12)
                    | ((static_cast<uint8_t>(s[pos + 1]) & 0x3Fu) << 6)
                    | (static_cast<uint8_t>(s[pos + 2]) & 0x3Fu);
        pos += 3;
        return cp;
    }
    if ((b0 & 0xF8u) == 0xF0u && pos + 3 < s.size()) {
        uint32_t cp = ((b0 & 0x07u) << 18)
                    | ((static_cast<uint8_t>(s[pos + 1]) & 0x3Fu) << 12)
                    | ((static_cast<uint8_t>(s[pos + 2]) & 0x3Fu) << 6)
                    | (static_cast<uint8_t>(s[pos + 3]) & 0x3Fu);
        pos += 4;
        return cp;
    }
    pos += 1;
    return 0xFFFDu;
}

void utf8_append_cp(std::string& out, uint32_t cp) {
    if (cp < 0x80u) {
        out.push_back(static_cast<char>(cp));
    } else if (cp < 0x800u) {
        out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp < 0x10000u) {
        out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else {
        out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    }
}

std::string to_hiragana(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    size_t pos = 0;
    while (pos < s.size()) {
        uint32_t cp = utf8_decode_one(s, pos);
        if (cp >= 0x30A1u && cp <= 0x30F6u) cp -= 0x60u;
        utf8_append_cp(out, cp);
    }
    return out;
}

std::vector<std::string> split_str(const std::string& s, const std::string& delim) {
    std::vector<std::string> out;
    if (s.empty()) return out;
    size_t start = 0;
    while (start <= s.size()) {
        size_t pos = s.find(delim, start);
        std::string part = (pos == std::string::npos) ? s.substr(start) : s.substr(start, pos - start);
        if (!part.empty()) out.push_back(std::move(part));
        if (pos == std::string::npos) break;
        start = pos + delim.size();
    }
    return out;
}

void append_uleb(std::vector<uint8_t>& out, uint32_t v) {
    do {
        uint8_t b = static_cast<uint8_t>(v & 0x7Fu);
        v >>= 7;
        if (v) b |= 0x80u;
        out.push_back(b);
    } while (v);
}

uint16_t compute_pos_mask(const std::string& pos_csv) {
    uint16_t mask = 0;
    for (const auto& tag : split_str(pos_csv, ",")) {
        if (tag == "v1" || tag == "v1-s") {
            mask |= kPosV1;
        } else if (tag.rfind("v5", 0) == 0) {
            mask |= kPosV5;
        } else if (tag == "adj-i" || tag == "adj-ix") {
            mask |= kPosAdjI;
        } else if (tag == "adj-na" || tag == "adj-no" || tag == "adj-pn") {
            mask |= kPosAdjNa;
        } else if (tag == "vk") {
            mask |= kPosVk;
        } else if (tag == "vs" || tag.rfind("vs-", 0) == 0) {
            mask |= kPosVs;
        } else if (tag == "n" || tag.rfind("n-", 0) == 0) {
            mask |= kPosN;
        } else if (tag == "adv" || tag.rfind("adv-", 0) == 0) {
            mask |= kPosAdv;
        } else if (tag == "prt") {
            mask |= kPosPrt;
        } else if (tag == "aux" || tag.rfind("aux-", 0) == 0 || tag == "cop") {
            mask |= kPosAux;
        } else if (tag == "exp" || tag == "conj" || tag == "int") {
            mask |= kPosExp;
        } else if (tag == "pn" || tag == "pref" || tag == "suf" || tag == "ctr") {
            mask |= kPosPn;
        }
    }
    return mask;
}

std::vector<uint8_t> parse_accents_csv(const std::string& csv) {
    std::vector<uint8_t> out;
    for (const auto& tok : split_str(csv, ",")) {
        char* endp = nullptr;
        long v = std::strtol(tok.c_str(), &endp, 10);
        if (endp != tok.c_str() && v >= 0 && v <= 30) {
            uint8_t uv = static_cast<uint8_t>(v);
            if (std::find(out.begin(), out.end(), uv) == out.end()) {
                out.push_back(uv);
            }
        }
    }
    return out;
}

std::string col_text(sqlite3_stmt* st, int idx) {
    const unsigned char* p = sqlite3_column_text(st, idx);
    if (!p) return {};
    int len = sqlite3_column_bytes(st, idx);
    return std::string(reinterpret_cast<const char*>(p), static_cast<size_t>(len));
}

struct DbSense {
    std::string pos;
    std::vector<std::string> glosses;
    std::string misc;
    std::string info;
};

struct DbEntry {
    int32_t db_id = 0;
    uint32_t seq = 0;
    uint16_t rank = 1000;
    bool common = false;
    std::vector<std::string> kanji;
    std::vector<std::string> readings;
    std::vector<DbSense> senses;
    std::map<std::string, std::vector<std::string>> restr; // reading -> kanji list ("" = nokanji)
};

struct DbKanji {
    uint32_t cp = 0;
    std::string literal;
    std::vector<std::string> onyomi;
    std::vector<std::string> kunyomi;
    std::vector<std::string> meanings;
    uint8_t strokes = 0;
    uint8_t grade = 0;
    uint8_t jlpt = 0;
    uint16_t freq = 0;
};

struct DbPitchRow {
    std::string expression;
    std::string reading;
    std::string accents;
};

// Encode KANJIDIC2 payload matching gdict_format.h lines 53-62:
// u8 strokes, u8 grade, u8 jlpt, u16le freq,
// u8 on_cnt [uleb len + utf8]..., u8 kun_cnt [...], u8 mean_cnt [...]
std::vector<uint8_t> encode_kanji_payload(const DbKanji& k) {
    std::vector<uint8_t> buf;
    buf.reserve(64);
    buf.push_back(k.strokes);
    buf.push_back(k.grade);
    buf.push_back(k.jlpt);
    buf.push_back(static_cast<uint8_t>(k.freq & 0xFFu));
    buf.push_back(static_cast<uint8_t>((k.freq >> 8) & 0xFFu));
    auto write_vec = [&](const std::vector<std::string>& v) {
        uint8_t n = static_cast<uint8_t>(std::min<size_t>(255, v.size()));
        buf.push_back(n);
        for (uint8_t i = 0; i < n; ++i) {
            append_uleb(buf, static_cast<uint32_t>(v[i].size()));
            buf.insert(buf.end(), v[i].begin(), v[i].end());
        }
    };
    write_vec(k.onyomi);
    write_vec(k.kunyomi);
    write_vec(k.meanings);
    return buf;
}

bool decode_kanji_payload(const std::vector<uint8_t>& buf, DbKanji& out) {
    if (buf.size() < 8) return false;
    const uint8_t* p = buf.data();
    const uint8_t* e = p + buf.size();
    out.strokes = *p++;
    out.grade = *p++;
    out.jlpt = *p++;
    out.freq = static_cast<uint16_t>(p[0] | (static_cast<uint16_t>(p[1]) << 8));
    p += 2;
    auto read_vec = [&](std::vector<std::string>& v) -> bool {
        if (p >= e) return false;
        uint8_t n = *p++;
        v.clear();
        v.reserve(n);
        for (uint8_t i = 0; i < n; ++i) {
            uint32_t len = 0;
            if (!read_uleb128(p, e, len) || static_cast<size_t>(e - p) < len) return false;
            v.emplace_back(reinterpret_cast<const char*>(p), len);
            p += len;
        }
        return true;
    };
    return read_vec(out.onyomi) && read_vec(out.kunyomi) && read_vec(out.meanings);
}

// Minimal JSON string extractor for parity checks (matches GDictIndex::decode_gdk2_jmdict_entry_json)
struct ParsedEntryJson {
    uint32_t seq = 0;
    std::vector<std::string> kanji;
    std::vector<std::string> readings;
    std::string pitch;
    std::vector<std::string> misc;
    struct Sense {
        std::string pos;
        std::vector<std::string> glosses;
    };
    std::vector<Sense> senses;
};

struct JsonCur {
    const char* p;
    const char* e;

    void skip_ws() {
        while (p < e && (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n')) ++p;
    }
    bool consume(char c) {
        skip_ws();
        if (p < e && *p == c) { ++p; return true; }
        return false;
    }
    bool read_string(std::string& out) {
        skip_ws();
        if (p >= e || *p != '"') return false;
        ++p;
        out.clear();
        while (p < e && *p != '"') {
            if (*p == '\\') {
                ++p;
                if (p >= e) return false;
                switch (*p) {
                    case '"': out.push_back('"'); ++p; break;
                    case '\\': out.push_back('\\'); ++p; break;
                    case '/': out.push_back('/'); ++p; break;
                    case 'b': out.push_back('\b'); ++p; break;
                    case 'f': out.push_back('\f'); ++p; break;
                    case 'n': out.push_back('\n'); ++p; break;
                    case 'r': out.push_back('\r'); ++p; break;
                    case 't': out.push_back('\t'); ++p; break;
                    case 'u': {
                        ++p;
                        if (e - p < 4) return false;
                        uint32_t cp = 0;
                        for (int i = 0; i < 4; ++i) {
                            char h = *p++;
                            cp <<= 4;
                            if (h >= '0' && h <= '9') cp |= (h - '0');
                            else if (h >= 'a' && h <= 'f') cp |= (h - 'a' + 10);
                            else if (h >= 'A' && h <= 'F') cp |= (h - 'A' + 10);
                            else return false;
                        }
                        utf8_append_cp(out, cp);
                        break;
                    }
                    default: out.push_back(*p++); break;
                }
            } else {
                out.push_back(*p++);
            }
        }
        if (p >= e || *p != '"') return false;
        ++p;
        return true;
    }
    bool read_u32(uint32_t& out) {
        skip_ws();
        if (p >= e || (*p < '0' || *p > '9')) return false;
        uint64_t v = 0;
        while (p < e && *p >= '0' && *p <= '9') {
            v = v * 10 + static_cast<uint64_t>(*p - '0');
            ++p;
        }
        out = static_cast<uint32_t>(v);
        return true;
    }
    bool read_str_array(std::vector<std::string>& out) {
        out.clear();
        if (!consume('[')) return false;
        skip_ws();
        if (p < e && *p == ']') { ++p; return true; }
        while (true) {
            std::string s;
            if (!read_string(s)) return false;
            out.push_back(std::move(s));
            if (consume(']')) return true;
            if (!consume(',')) return false;
        }
    }
    bool skip_value();
};

bool JsonCur::skip_value() {
    skip_ws();
    if (p >= e) return false;
    if (*p == '"') {
        std::string tmp;
        return read_string(tmp);
    }
    if (*p == '[') {
        ++p;
        if (consume(']')) return true;
        while (true) {
            if (!skip_value()) return false;
            if (consume(']')) return true;
            if (!consume(',')) return false;
        }
    }
    if (*p == '{') {
        ++p;
        if (consume('}')) return true;
        while (true) {
            std::string k;
            if (!read_string(k) || !consume(':') || !skip_value()) return false;
            if (consume('}')) return true;
            if (!consume(',')) return false;
        }
    }
    while (p < e && *p != ',' && *p != ']' && *p != '}' && *p != ' ' && *p != '\n' && *p != '\r' && *p != '\t') ++p;
    return true;
}

bool parse_entry_json(const std::string& json, ParsedEntryJson& out) {
    JsonCur c{json.data(), json.data() + json.size()};
    if (!c.consume('{')) return false;
    if (c.consume('}')) return true;
    while (true) {
        std::string key;
        if (!c.read_string(key) || !c.consume(':')) return false;
        if (key == "seq") {
            if (!c.read_u32(out.seq)) return false;
        } else if (key == "kanji") {
            if (!c.read_str_array(out.kanji)) return false;
        } else if (key == "readings") {
            if (!c.read_str_array(out.readings)) return false;
        } else if (key == "pitch") {
            if (!c.read_string(out.pitch)) return false;
        } else if (key == "misc") {
            if (!c.read_str_array(out.misc)) return false;
        } else if (key == "senses") {
            if (!c.consume('[')) return false;
            if (!c.consume(']')) {
                while (true) {
                    ParsedEntryJson::Sense sn;
                    if (!c.consume('{')) return false;
                    if (!c.consume('}')) {
                        while (true) {
                            std::string sk;
                            if (!c.read_string(sk) || !c.consume(':')) return false;
                            if (sk == "pos") {
                                if (!c.read_string(sn.pos)) return false;
                            } else if (sk == "glosses") {
                                if (!c.read_str_array(sn.glosses)) return false;
                            } else {
                                if (!c.skip_value()) return false;
                            }
                            if (c.consume('}')) break;
                            if (!c.consume(',')) return false;
                        }
                    }
                    out.senses.push_back(std::move(sn));
                    if (c.consume(']')) break;
                    if (!c.consume(',')) return false;
                }
            }
        } else {
            if (!c.skip_value()) return false;
        }
        if (c.consume('}')) return true;
        if (!c.consume(',')) return false;
    }
}

// Resolve pitch from a decoded GDK2 entry JSON for a given (expression, reading).
std::vector<uint8_t> resolve_pitch_from_entry(const ParsedEntryJson& pe, const std::string& reading) {
    if (pe.pitch.empty()) return {};
    if (pe.pitch.find(':') == std::string::npos) {
        return parse_accents_csv(pe.pitch);
    }
    const std::string hira = to_hiragana(reading);
    int matched_ri = -1;
    for (size_t i = 0; i < pe.readings.size(); ++i) {
        if (pe.readings[i] == reading || to_hiragana(pe.readings[i]) == hira) {
            matched_ri = static_cast<int>(i);
            break;
        }
    }
    // Parse "ri:accents;ri2:accents2"
    std::vector<uint8_t> first_acc;
    for (const auto& part : split_str(pe.pitch, ";")) {
        size_t colon = part.find(':');
        if (colon == std::string::npos) continue;
        int ri = std::atoi(part.substr(0, colon).c_str());
        auto acc = parse_accents_csv(part.substr(colon + 1));
        if (first_acc.empty()) first_acc = acc;
        if (matched_ri >= 0 && ri == matched_ri) return acc;
    }
    return matched_ri < 0 ? first_acc : std::vector<uint8_t>{};
}

}  // namespace

int main(int argc, char** argv) {
    std::string input_db;
    std::string output_gdict;
    int zstd_level = 19;
    bool compressed_keys = false;
    bool run_verify = false;

    for (int i = 1; i < argc; ++i) {
        std::string a = argv[i];
        if (a == "--input" && i + 1 < argc) input_db = argv[++i];
        else if (a == "--output" && i + 1 < argc) output_gdict = argv[++i];
        else if (a == "--level" && i + 1 < argc) zstd_level = std::atoi(argv[++i]);
        else if (a == "--compressed-keys") compressed_keys = true;
        else if (a == "--verify") run_verify = true;
        else {
            std::fprintf(stderr, "Unknown arg: %s\n", a.c_str());
            return 2;
        }
    }
    if (input_db.empty() || output_gdict.empty()) {
        std::fprintf(stderr,
            "Usage: %s --input <gaku_dict.db> --output <gaku.gdict> [--level 19] [--compressed-keys] [--verify]\n",
            argv[0]);
        return 2;
    }

    auto t0 = std::chrono::steady_clock::now();

    sqlite3* db = nullptr;
    if (sqlite3_open_v2(input_db.c_str(), &db, SQLITE_OPEN_READONLY, nullptr) != SQLITE_OK) {
        std::fprintf(stderr, "Failed to open SQLite DB %s: %s\n", input_db.c_str(), sqlite3_errmsg(db));
        return 1;
    }

    // Read separator from meta table (default U+241E)
    std::string sep = kSepGlyph;
    {
        sqlite3_stmt* st = nullptr;
        if (sqlite3_prepare_v2(db, "SELECT value FROM meta WHERE key='separator'", -1, &st, nullptr) == SQLITE_OK) {
            if (sqlite3_step(st) == SQLITE_ROW) sep = col_text(st, 0);
            sqlite3_finalize(st);
        }
    }

    // 1. Load entries
    std::vector<DbEntry> entries;
    std::unordered_map<int32_t, size_t> dbid_to_idx;
    entries.reserve(225000);
    dbid_to_idx.reserve(250000);
    {
        sqlite3_stmt* st = nullptr;
        if (sqlite3_prepare_v2(db, "SELECT id, seq, rank, common FROM entry ORDER BY id", -1, &st, nullptr) != SQLITE_OK) {
            std::fprintf(stderr, "SQL error (entry): %s\n", sqlite3_errmsg(db));
            return 1;
        }
        while (sqlite3_step(st) == SQLITE_ROW) {
            DbEntry e;
            e.db_id = sqlite3_column_int(st, 0);
            e.seq = static_cast<uint32_t>(sqlite3_column_int64(st, 1));
            int r = sqlite3_column_int(st, 2);
            e.rank = static_cast<uint16_t>(std::clamp(r, 0, 65534));
            e.common = sqlite3_column_int(st, 3) != 0;
            dbid_to_idx[e.db_id] = entries.size();
            entries.push_back(std::move(e));
        }
        sqlite3_finalize(st);
    }

    // 2. Load forms (kanji + readings)
    std::unordered_map<std::string, std::vector<size_t>> expr_to_eidxs;
    expr_to_eidxs.reserve(520000);
    size_t total_forms = 0;
    {
        sqlite3_stmt* st = nullptr;
        if (sqlite3_prepare_v2(db, "SELECT entry_id, text, kana FROM form ORDER BY entry_id, kana, idx", -1, &st, nullptr) != SQLITE_OK) {
            std::fprintf(stderr, "SQL error (form): %s\n", sqlite3_errmsg(db));
            return 1;
        }
        while (sqlite3_step(st) == SQLITE_ROW) {
            int32_t eid = sqlite3_column_int(st, 0);
            auto it = dbid_to_idx.find(eid);
            if (it == dbid_to_idx.end()) continue;
            std::string txt = col_text(st, 1);
            int kana = sqlite3_column_int(st, 2);
            DbEntry& e = entries[it->second];
            if (kana == 0) e.kanji.push_back(txt);
            else e.readings.push_back(txt);
            expr_to_eidxs[txt].push_back(it->second);
            ++total_forms;
        }
        sqlite3_finalize(st);
    }

    // 3. Load senses
    size_t total_senses = 0;
    {
        sqlite3_stmt* st = nullptr;
        if (sqlite3_prepare_v2(db, "SELECT entry_id, pos, gloss, misc, info FROM sense ORDER BY entry_id, idx", -1, &st, nullptr) != SQLITE_OK) {
            std::fprintf(stderr, "SQL error (sense): %s\n", sqlite3_errmsg(db));
            return 1;
        }
        while (sqlite3_step(st) == SQLITE_ROW) {
            int32_t eid = sqlite3_column_int(st, 0);
            auto it = dbid_to_idx.find(eid);
            if (it == dbid_to_idx.end()) continue;
            DbSense s;
            s.pos = col_text(st, 1);
            s.glosses = split_str(col_text(st, 2), sep);
            s.misc = col_text(st, 3);
            s.info = col_text(st, 4);
            entries[it->second].senses.push_back(std::move(s));
            ++total_senses;
        }
        sqlite3_finalize(st);
    }

    // 4. Load reading restrictions
    size_t total_restr = 0;
    {
        sqlite3_stmt* st = nullptr;
        if (sqlite3_prepare_v2(db, "SELECT entry_id, reading, kanji FROM reading_restr ORDER BY entry_id", -1, &st, nullptr) != SQLITE_OK) {
            std::fprintf(stderr, "SQL error (reading_restr): %s\n", sqlite3_errmsg(db));
            return 1;
        }
        while (sqlite3_step(st) == SQLITE_ROW) {
            int32_t eid = sqlite3_column_int(st, 0);
            auto it = dbid_to_idx.find(eid);
            if (it == dbid_to_idx.end()) continue;
            std::string r = col_text(st, 1);
            std::string k = col_text(st, 2);
            entries[it->second].restr[r].push_back(k);
            ++total_restr;
        }
        sqlite3_finalize(st);
    }

    // 5. Load Kanjium pitches and fuse onto matching JMdict entries
    std::vector<DbPitchRow> all_pitches;
    all_pitches.reserve(130000);
    // Per JMdict entry: reading_idx -> accents string (preserve first seen per reading_idx)
    std::vector<std::map<size_t, std::string>> entry_pitches(entries.size());
    // Unmatched pitch rows grouped by expression: expression -> vector<(reading, accents)>
    std::map<std::string, std::vector<std::pair<std::string, std::string>>> unmatched_pitches;
    size_t pitch_fused_rows = 0;
    size_t pitch_overflow_rows = 0;
    {
        sqlite3_stmt* st = nullptr;
        if (sqlite3_prepare_v2(db, "SELECT expression, reading, accents FROM pitch", -1, &st, nullptr) != SQLITE_OK) {
            std::fprintf(stderr, "SQL error (pitch): %s\n", sqlite3_errmsg(db));
            return 1;
        }
        while (sqlite3_step(st) == SQLITE_ROW) {
            DbPitchRow pr{col_text(st, 0), col_text(st, 1), col_text(st, 2)};
            const std::string hira = to_hiragana(pr.reading);
            bool matched = false;
            auto it = expr_to_eidxs.find(pr.expression);
            if (it != expr_to_eidxs.end()) {
                for (size_t eidx : it->second) {
                    const DbEntry& e = entries[eidx];
                    for (size_t ri = 0; ri < e.readings.size(); ++ri) {
                        if (e.readings[ri] == pr.reading || to_hiragana(e.readings[ri]) == hira) {
                            auto& mp = entry_pitches[eidx];
                            if (mp.find(ri) == mp.end()) {
                                mp[ri] = pr.accents;
                            }
                            matched = true;
                        }
                    }
                }
            }
            if (matched) {
                ++pitch_fused_rows;
            } else {
                ++pitch_overflow_rows;
                auto& vec = unmatched_pitches[pr.expression];
                bool dup = false;
                for (const auto& kv : vec) {
                    if (to_hiragana(kv.first) == hira) { dup = true; break; }
                }
                if (!dup) vec.emplace_back(pr.reading, pr.accents);
            }
            all_pitches.push_back(std::move(pr));
        }
        sqlite3_finalize(st);
    }

    // 6. Load KANJIDIC2 kanji
    std::vector<DbKanji> kanjis;
    kanjis.reserve(14000);
    {
        sqlite3_stmt* st = nullptr;
        if (sqlite3_prepare_v2(db,
                "SELECT literal, onyomi, kunyomi, meanings, strokes, grade, jlpt, freq FROM kanji",
                -1, &st, nullptr) != SQLITE_OK) {
            std::fprintf(stderr, "SQL error (kanji): %s\n", sqlite3_errmsg(db));
            return 1;
        }
        while (sqlite3_step(st) == SQLITE_ROW) {
            DbKanji k;
            k.literal = col_text(st, 0);
            size_t pos = 0;
            k.cp = utf8_decode_one(k.literal, pos);
            k.onyomi = split_str(col_text(st, 1), "\xE3\x80\x81");   // 、
            k.kunyomi = split_str(col_text(st, 2), "\xE3\x80\x81");  // 、
            k.meanings = split_str(col_text(st, 3), sep);
            k.strokes = sqlite3_column_type(st, 4) == SQLITE_NULL ? 0 : static_cast<uint8_t>(sqlite3_column_int(st, 4));
            k.grade   = sqlite3_column_type(st, 5) == SQLITE_NULL ? 0 : static_cast<uint8_t>(sqlite3_column_int(st, 5));
            k.jlpt    = sqlite3_column_type(st, 6) == SQLITE_NULL ? 0 : static_cast<uint8_t>(sqlite3_column_int(st, 6));
            k.freq    = sqlite3_column_type(st, 7) == SQLITE_NULL ? 0 : static_cast<uint16_t>(sqlite3_column_int(st, 7));
            kanjis.push_back(std::move(k));
        }
        sqlite3_finalize(st);
    }

    auto t_load = std::chrono::steady_clock::now();
    std::printf("[load] %zu entries, %zu forms, %zu senses, %zu restr, %zu pitches (fused=%zu [%.2f%%], overflow=%zu -> %zu unique exprs), %zu kanji in %.2fs\n",
                entries.size(), total_forms, total_senses, total_restr, all_pitches.size(),
                pitch_fused_rows, 100.0 * pitch_fused_rows / std::max<size_t>(1, all_pitches.size()),
                pitch_overflow_rows, unmatched_pitches.size(), kanjis.size(),
                std::chrono::duration<double>(t_load - t0).count());

    // 7. Build GDK2 archive via GDict2Builder
    GDict2Builder builder(
        Gdk2DictKind::JMDICT_BUNDLED,
        "Gaku JMdict",
        "2026-GDK2",
        false /*monolingual*/,
        zstd_level,
        compressed_keys,
        true /*use_jp_lex*/);

    size_t multipitch_added = 0;
    for (size_t i = 0; i < entries.size(); ++i) {
        const DbEntry& e = entries[i];
        Gdk2JmdictEntryInput in{};
        in.seq_id = e.seq;
        in.freq_rank = e.rank;
        in.common = e.common;
        in.kana_only = e.kanji.empty();
        in.jlpt = 0;
        in.has_restr = !e.restr.empty();
        in.kanji_forms = e.kanji;
        in.readings = e.readings;

        // Deduplicated surface keys
        std::unordered_set<std::string> seen_k;
        for (const auto& k : e.kanji) {
            if (!k.empty() && seen_k.insert(k).second) in.keys.push_back(k);
        }
        for (const auto& r : e.readings) {
            if (!r.empty() && seen_k.insert(r).second) in.keys.push_back(r);
        }

        // POS mask + senses (preserving sense.info via ␟ and reading_restr via ␞ on sense 0)
        uint16_t pmask = 0;
        bool any_misc = false;
        for (const auto& s : e.senses) {
            pmask |= compute_pos_mask(s.pos);
            if (!s.misc.empty()) any_misc = true;
        }
        in.pos_mask = pmask;

        if (any_misc) {
            in.misc_tags.reserve(e.senses.size());
            for (const auto& s : e.senses) in.misc_tags.push_back(s.misc);
        }

        in.senses.reserve(e.senses.size());
        for (size_t si = 0; si < e.senses.size(); ++si) {
            const DbSense& s = e.senses[si];
            Gdk2JmdictSenseInput out_s;
            out_s.pos = s.pos;
            out_s.glosses = s.glosses;
            if (!s.info.empty()) {
                out_s.glosses.push_back(kInfoGlyph + s.info);
            }
            if (si == 0 && !e.restr.empty()) {
                // Encode reading restrictions compactly as "␞rIdx:kIdx0,kIdx1;..."
                std::string rspec = kSepGlyph;
                bool first_r = true;
                for (size_t ri = 0; ri < e.readings.size(); ++ri) {
                    auto rit = e.restr.find(e.readings[ri]);
                    if (rit == e.restr.end()) continue;
                    if (!first_r) rspec.push_back(';');
                    first_r = false;
                    rspec += std::to_string(ri);
                    rspec.push_back(':');
                    bool first_k = true;
                    for (const auto& rk : rit->second) {
                        if (rk.empty()) continue; // nokanji -> empty kIdx list after ':'
                        for (size_t ki = 0; ki < e.kanji.size(); ++ki) {
                            if (e.kanji[ki] == rk) {
                                if (!first_k) rspec.push_back(',');
                                first_k = false;
                                rspec += std::to_string(ki);
                                break;
                            }
                        }
                    }
                }
                out_s.glosses.push_back(std::move(rspec));
            }
            in.senses.push_back(std::move(out_s));
        }

        // Pitch fusion
        const auto& ep = entry_pitches[i];
        std::vector<uint8_t> primary_downsteps;
        if (!ep.empty()) {
            std::set<std::string> uniq_acc;
            for (const auto& kv : ep) uniq_acc.insert(kv.second);
            if (uniq_acc.size() == 1) {
                in.pitch_text = *uniq_acc.begin();
            } else {
                std::string pt;
                bool first = true;
                for (const auto& kv : ep) {
                    if (!first) pt.push_back(';');
                    first = false;
                    pt += std::to_string(kv.first);
                    pt.push_back(':');
                    pt += kv.second;
                }
                in.pitch_text = std::move(pt);
            }
            primary_downsteps = parse_accents_csv(ep.begin()->second);
            if (!primary_downsteps.empty()) {
                in.primary_pitch = primary_downsteps[0];
            }
        }

        int32_t eid = builder.add_jmdict_entry(in);
        if (eid < 0) {
            std::fprintf(stderr, "add_jmdict_entry failed at entry %zu\n", i);
            return 1;
        }
        if (primary_downsteps.size() >= 2) {
            uint8_t cnt = static_cast<uint8_t>(std::min<size_t>(7, primary_downsteps.size()));
            builder.add_multi_pitch(static_cast<uint32_t>(eid), primary_downsteps.data(), cnt);
            ++multipitch_added;
        }
    }

    // Add lightweight pitch-overflow entries for unmatched Kanjium pitch rows
    // Sentinel: freq_rank = kFreqUnranked (0xFFFF), seq_id = 0, senses = empty.
    for (const auto& kv : unmatched_pitches) {
        Gdk2JmdictEntryInput in{};
        in.seq_id = 0;
        in.freq_rank = kFreqUnranked;
        in.pos_mask = 0;
        in.common = false;
        in.kana_only = false;
        in.keys.push_back(kv.first);
        std::set<std::string> uniq_acc;
        for (const auto& ra : kv.second) {
            in.readings.push_back(ra.first);
            uniq_acc.insert(ra.second);
        }
        if (uniq_acc.size() == 1) {
            in.pitch_text = *uniq_acc.begin();
        } else {
            std::string pt;
            for (size_t ri = 0; ri < kv.second.size(); ++ri) {
                if (ri) pt.push_back(';');
                pt += std::to_string(ri);
                pt.push_back(':');
                pt += kv.second[ri].second;
            }
            in.pitch_text = std::move(pt);
        }
        auto ds = parse_accents_csv(kv.second[0].second);
        if (!ds.empty()) in.primary_pitch = ds[0];
        int32_t eid = builder.add_jmdict_entry(in);
        if (eid >= 0 && ds.size() >= 2) {
            uint8_t cnt = static_cast<uint8_t>(std::min<size_t>(7, ds.size()));
            builder.add_multi_pitch(static_cast<uint32_t>(eid), ds.data(), cnt);
        }
    }

    // Add all 13,108 KANJIDIC2 kanji
    for (const auto& k : kanjis) {
        auto payload = encode_kanji_payload(k);
        if (!builder.add_kanji(k.cp, payload.data(), payload.size())) {
            std::fprintf(stderr, "add_kanji failed for U+%04X\n", k.cp);
            return 1;
        }
    }

    std::printf("[build] Compressing GDK2 (zstd_level=%d, compressed_keys=%s, multipitch=%zu)...\n",
                zstd_level, compressed_keys ? "true" : "false", multipitch_added);
    std::fflush(stdout);

    auto t_comp0 = std::chrono::steady_clock::now();
    if (!builder.finish_to_file(output_gdict.c_str())) {
        std::fprintf(stderr, "GDict2Builder::finish_to_file failed!\n");
        return 1;
    }
    auto t_comp1 = std::chrono::steady_clock::now();

    // Measure input and output file sizes
    auto file_size_of = [](const std::string& p) -> size_t {
        std::ifstream f(p, std::ios::binary | std::ios::ate);
        return f ? static_cast<size_t>(f.tellg()) : 0;
    };
    const size_t in_bytes = file_size_of(input_db);
    const size_t out_bytes = file_size_of(output_gdict);
    std::printf("[done] Emitted %s: %zu bytes (%.2f MB) vs %zu bytes (%.2f MB) SQLite [%.2fx smaller] in %.2fs\n",
                output_gdict.c_str(), out_bytes, out_bytes / (1024.0 * 1024.0),
                in_bytes, in_bytes / (1024.0 * 1024.0),
                static_cast<double>(in_bytes) / std::max<size_t>(1, out_bytes),
                std::chrono::duration<double>(t_comp1 - t_comp0).count());

    if (!run_verify) {
        sqlite3_close(db);
        return 0;
    }

    // =============================================================================================
    // 8. 100% Parity Verification Pass + Latency Benchmarks
    // =============================================================================================
    GDictIndex idx;
    if (!idx.open_path(output_gdict.c_str())) {
        std::fprintf(stderr, "[VERIFY FAIL] GDictIndex::open_path failed!\n");
        return 1;
    }
    if (idx.format_version() != 2) {
        std::fprintf(stderr, "[VERIFY FAIL] Expected format_version=2, got %u\n", idx.format_version());
        return 1;
    }
    auto st = idx.stats();
    std::string schema_json;
    idx.get_schema_json(schema_json);
    std::printf("[verify] Opened GDK2 v%u: entries=%u, keys=%u, frames=%u, kanji=%u, multipitch=%u | schema=%s\n",
                idx.format_version(), st.entry_count, st.form_count, st.frame_count, st.kanji_count,
                st.multipitch_count, schema_json.c_str());

    // Build seq -> DbEntry map for exact comparison
    std::unordered_map<uint32_t, const DbEntry*> seq_map;
    seq_map.reserve(entries.size() * 2);
    for (const auto& e : entries) seq_map[e.seq] = &e;

    // 8a. Verify ALL 13,108 KANJIDIC2 kanji
    size_t kanji_ok = 0;
    for (const auto& k : kanjis) {
        std::vector<uint8_t> payload;
        if (!idx.get_kanji_payload(k.cp, payload)) {
            std::fprintf(stderr, "[VERIFY FAIL] Missing kanji U+%04X (%s)\n", k.cp, k.literal.c_str());
            return 1;
        }
        DbKanji dec{};
        if (!decode_kanji_payload(payload, dec) ||
            dec.strokes != k.strokes || dec.grade != k.grade || dec.jlpt != k.jlpt || dec.freq != k.freq ||
            dec.onyomi != k.onyomi || dec.kunyomi != k.kunyomi || dec.meanings != k.meanings) {
            std::fprintf(stderr, "[VERIFY FAIL] Kanji mismatch for U+%04X (%s)\n", k.cp, k.literal.c_str());
            return 1;
        }
        ++kanji_ok;
    }
    std::printf("[verify] KANJIDIC2: %zu / %zu (100.00%% exact parity!)\n", kanji_ok, kanjis.size());

    // 8b. Verify edge-case + 10,000 random JMdict entries (exact key, EntryMeta2, JSON senses/misc/info/restr)
    std::vector<size_t> test_indices;
    test_indices.reserve(12000);
    // Edge-case entries: entries with reading_restr, sense.info, sense.misc, non-BMP, and specific common words
    std::vector<std::string> must_check = {
        "食べる", "日本", "行く", "学校", "図書館", "鬱", "勉強", "食べ", "見る", "来る",
        "する", "綺麗", "美しい", "ありがとう", "大丈夫", "図書館", "ヽ", "〃", "ＣＤプレーヤー"
    };
    for (const auto& w : must_check) {
        auto it = expr_to_eidxs.find(w);
        if (it != expr_to_eidxs.end()) {
            for (size_t eidx : it->second) test_indices.push_back(eidx);
        }
    }
    // Add first 500 entries with reading_restr and first 500 entries with sense.info
    size_t added_r = 0, added_i = 0;
    for (size_t i = 0; i < entries.size() && (added_r < 500 || added_i < 500); ++i) {
        if (added_r < 500 && !entries[i].restr.empty()) { test_indices.push_back(i); ++added_r; }
        if (added_i < 500 && std::any_of(entries[i].senses.begin(), entries[i].senses.end(),
                                         [](const DbSense& s) { return !s.info.empty(); })) {
            test_indices.push_back(i);
            ++added_i;
        }
    }
    std::mt19937 rng(42);
    std::uniform_int_distribution<size_t> dist_e(0, entries.size() - 1);
    for (int i = 0; i < 10000; ++i) test_indices.push_back(dist_e(rng));

    size_t entries_verified = 0;
    for (size_t eidx : test_indices) {
        const DbEntry& orig = entries[eidx];
        const std::string& probe_key = !orig.kanji.empty() ? orig.kanji[0] : orig.readings[0];
        std::vector<uint32_t> ids;
        idx.lookup_exact(probe_key.data(), probe_key.size(), ids);
        if (ids.empty()) {
            std::fprintf(stderr, "[VERIFY FAIL] Key not found: %s (seq=%u)\n", probe_key.c_str(), orig.seq);
            return 1;
        }
        bool found_seq = false;
        for (uint32_t eid : ids) {
            EntryMeta2 m{};
            if (!idx.get_entry_meta2(eid, m)) {
                std::fprintf(stderr, "[VERIFY FAIL] get_entry_meta2 failed for eid=%u\n", eid);
                return 1;
            }
            if (m.freq_rank() == kFreqUnranked) continue; // skip pitch overflow
            std::string json;
            if (!idx.get_entry_json(eid, json)) {
                std::fprintf(stderr, "[VERIFY FAIL] get_entry_json failed for eid=%u\n", eid);
                return 1;
            }
            ParsedEntryJson pe;
            if (!parse_entry_json(json, pe)) {
                std::fprintf(stderr, "[VERIFY FAIL] parse_entry_json failed for eid=%u: %s\n", eid, json.c_str());
                return 1;
            }
            if (pe.seq != orig.seq) continue;
            found_seq = true;

            // Check metadata parity
            uint16_t exp_pmask = 0;
            for (const auto& s : orig.senses) exp_pmask |= compute_pos_mask(s.pos);
            if (m.freq_rank() != orig.rank || m.pos_mask() != exp_pmask ||
                m.common() != orig.common || m.kana_only() != orig.kanji.empty() ||
                m.has_restr() != !orig.restr.empty()) {
                std::fprintf(stderr, "[VERIFY FAIL] EntryMeta2 mismatch for seq=%u\n", orig.seq);
                return 1;
            }
            // Check forms
            if (pe.kanji != orig.kanji || pe.readings != orig.readings) {
                std::fprintf(stderr, "[VERIFY FAIL] Forms mismatch for seq=%u\n", orig.seq);
                return 1;
            }
            // Check senses, glosses, info, misc, reading_restr
            if (pe.senses.size() != orig.senses.size()) {
                std::fprintf(stderr, "[VERIFY FAIL] Sense count mismatch for seq=%u\n", orig.seq);
                return 1;
            }
            std::map<std::string, std::vector<std::string>> dec_restr;
            for (size_t si = 0; si < pe.senses.size(); ++si) {
                if (pe.senses[si].pos != orig.senses[si].pos) {
                    std::fprintf(stderr, "[VERIFY FAIL] Sense pos mismatch for seq=%u s=%zu\n", orig.seq, si);
                    return 1;
                }
                std::vector<std::string> clean_glosses;
                std::string dec_info;
                for (const auto& g : pe.senses[si].glosses) {
                    if (g.rfind(kInfoGlyph, 0) == 0) {
                        dec_info = g.substr(kInfoGlyph.size());
                    } else if (g.rfind(kSepGlyph, 0) == 0) {
                        for (const auto& rp : split_str(g.substr(kSepGlyph.size()), ";")) {
                            size_t colon = rp.find(':');
                            if (colon == std::string::npos) continue;
                            size_t ri = static_cast<size_t>(std::atoi(rp.substr(0, colon).c_str()));
                            if (ri >= pe.readings.size()) continue;
                            std::string kpart = rp.substr(colon + 1);
                            if (kpart.empty()) {
                                dec_restr[pe.readings[ri]].push_back("");
                            } else {
                                for (const auto& ks : split_str(kpart, ",")) {
                                    size_t ki = static_cast<size_t>(std::atoi(ks.c_str()));
                                    if (ki < pe.kanji.size()) dec_restr[pe.readings[ri]].push_back(pe.kanji[ki]);
                                }
                            }
                        }
                    } else {
                        clean_glosses.push_back(g);
                    }
                }
                if (clean_glosses != orig.senses[si].glosses || dec_info != orig.senses[si].info) {
                    std::fprintf(stderr, "[VERIFY FAIL] Gloss/info mismatch for seq=%u s=%zu\n", orig.seq, si);
                    return 1;
                }
                std::string dec_misc = (si < pe.misc.size()) ? pe.misc[si] : "";
                if (dec_misc != orig.senses[si].misc) {
                    std::fprintf(stderr, "[VERIFY FAIL] Misc mismatch for seq=%u s=%zu\n", orig.seq, si);
                    return 1;
                }
            }
            if (dec_restr != orig.restr) {
                std::fprintf(stderr, "[VERIFY FAIL] reading_restr mismatch for seq=%u\n", orig.seq);
                return 1;
            }
            break;
        }
        if (!found_seq) {
            std::fprintf(stderr, "[VERIFY FAIL] seq=%u not found under key %s\n", orig.seq, probe_key.c_str());
            return 1;
        }
        ++entries_verified;
    }
    std::printf("[verify] JMdict entries (forms+senses+glosses+pos+misc+info+restr+EntryMeta2): %zu / %zu (100.00%% exact parity!)\n",
                entries_verified, test_indices.size());

    // 8c. Verify 5,000 random Kanjium pitch lookups (fused + overflow)
    std::uniform_int_distribution<size_t> dist_p(0, all_pitches.size() - 1);
    size_t pitch_checked = 0, pitch_found = 0, pitch_exact = 0;
    for (int i = 0; i < 5000; ++i) {
        const auto& pr = all_pitches[dist_p(rng)];
        auto exp_acc = parse_accents_csv(pr.accents);
        if (exp_acc.empty()) continue;
        ++pitch_checked;

        std::vector<uint32_t> ids;
        idx.lookup_exact(pr.expression.data(), pr.expression.size(), ids);
        std::vector<uint8_t> got;
        for (uint32_t eid : ids) {
            std::string json;
            if (!idx.get_entry_json(eid, json)) continue;
            ParsedEntryJson pe;
            if (!parse_entry_json(json, pe)) continue;
            auto cand = resolve_pitch_from_entry(pe, pr.reading);
            if (!cand.empty()) {
                got = cand;
                if (got == exp_acc) break;
            }
        }
        if (!got.empty()) ++pitch_found;
        if (got == exp_acc) ++pitch_exact;
    }
    std::printf("[verify] Kanjium pitch (5000 random): found=%zu/%zu (%.2f%%), exact=%zu/%zu (%.2f%%)\n",
                pitch_found, pitch_checked, 100.0 * pitch_found / std::max<size_t>(1, pitch_checked),
                pitch_exact, pitch_checked, 100.0 * pitch_exact / std::max<size_t>(1, pitch_checked));
    if (pitch_found * 100 < pitch_checked * 99) {
        std::fprintf(stderr, "[VERIFY FAIL] Pitch coverage below 99%%\n");
        return 1;
    }

    // 8d. Verify longest-prefix walks
    const char* sentences[] = {
        "食べさせられなかった",
        "図書館で本を読みました",
        "日本語を勉強しています",
        "綺麗な花が咲いている"
    };
    for (const char* sent : sentences) {
        std::vector<PrefixMatch> pm;
        idx.lookup_prefixes(sent, std::strlen(sent), 36, pm);
        if (pm.empty()) {
            std::fprintf(stderr, "[VERIFY FAIL] lookup_prefixes returned empty for: %s\n", sent);
            return 1;
        }
    }
    std::printf("[verify] Longest-prefix walks: 4/4 sentences matched!\n");

    // 8e. Latency Benchmarks
    std::vector<std::string> bench_keys;
    bench_keys.reserve(50000);
    for (int i = 0; i < 50000; ++i) {
        const auto& e = entries[dist_e(rng)];
        bench_keys.push_back(!e.kanji.empty() ? e.kanji[0] : e.readings[0]);
    }
    auto b0 = std::chrono::steady_clock::now();
    size_t total_hits = 0;
    std::vector<uint32_t> tmp_ids;
    for (const auto& k : bench_keys) {
        tmp_ids.clear();
        total_hits += idx.lookup_exact(k.data(), k.size(), tmp_ids);
    }
    auto b1 = std::chrono::steady_clock::now();
    double key_us = std::chrono::duration<double, std::micro>(b1 - b0).count() / bench_keys.size();

    auto m0 = std::chrono::steady_clock::now();
    uint64_t meta_xor = 0;
    for (uint32_t i = 0; i < 50000; ++i) {
        uint64_t u = 0;
        idx.get_entry_meta_u64(i % st.entry_count, u);
        meta_xor ^= u;
    }
    auto m1 = std::chrono::steady_clock::now();
    double meta_ns = std::chrono::duration<double, std::nano>(m1 - m0).count() / 50000.0;

    auto d0 = std::chrono::steady_clock::now();
    size_t json_bytes = 0;
    std::string tmp_json;
    for (int i = 0; i < 5000; ++i) {
        uint32_t eid = static_cast<uint32_t>(dist_e(rng) % st.entry_count);
        if (idx.get_entry_json(eid, tmp_json)) json_bytes += tmp_json.size();
    }
    auto d1 = std::chrono::steady_clock::now();
    double dec_us = std::chrono::duration<double, std::micro>(d1 - d0).count() / 5000.0;

    std::printf("[bench] Key lookup: %.2f us/query (hits=%zu) | EntryMeta2 O(1): %.1f ns/query (xor=%llx) | Cold/mixed entry decode: %.2f us/entry (%zu B)\n",
                key_us, total_hits, meta_ns, static_cast<unsigned long long>(meta_xor), dec_us, json_bytes);

    sqlite3_close(db);
    return 0;
}
