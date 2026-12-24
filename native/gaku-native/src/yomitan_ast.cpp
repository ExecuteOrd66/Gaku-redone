#include "gaku_native/yomitan_ast.h"
#include "gaku_native/gdict_format.h"
#include "gaku_native/jp_lex.h"

#include <cstdio>
#include <cstring>

namespace gaku {
namespace gdict {

namespace {

inline void push_uleb(std::vector<uint8_t>& out, uint32_t v) {
    do {
        uint8_t b = static_cast<uint8_t>(v & 0x7Fu);
        v >>= 7;
        if (v != 0) b |= 0x80u;
        out.push_back(b);
    } while (v != 0);
}

inline void push_str(std::vector<uint8_t>& out, const std::string& s) {
    push_uleb(out, static_cast<uint32_t>(s.size()));
    out.insert(out.end(), s.begin(), s.end());
}

inline bool read_str(const uint8_t*& ptr, const uint8_t* end, std::string& out) {
    uint32_t len = 0;
    if (!read_uleb128(ptr, end, len) || static_cast<size_t>(end - ptr) < len) return false;
    out.assign(reinterpret_cast<const char*>(ptr), len);
    ptr += len;
    return true;
}

inline uint32_t intern_impl(std::vector<std::string>& vec,
                            std::unordered_map<std::string, uint32_t>& mp,
                            const std::string& s) {
    auto it = mp.find(s);
    if (it != mp.end()) return it->second;
    uint32_t id = static_cast<uint32_t>(vec.size());
    vec.push_back(s);
    mp.emplace(s, id);
    return id;
}

void append_json_string(std::string& out, const char* s, size_t len) {
    out.push_back('"');
    for (size_t i = 0; i < len; ++i) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b";  break;
            case '\f': out += "\\f";  break;
            case '\n': out += "\\n";  break;
            case '\r': out += "\\r";  break;
            case '\t': out += "\\t";  break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
                break;
        }
    }
    out.push_back('"');
}

// =================================================================================================
// Zero-Dependency, Exception-Free Lightweight JSON Scanner (for Yomitan AST Encoding)
// =================================================================================================

struct JsonCursor {
    const char* p;
    const char* end;

    void skip_ws() {
        while (p < end && (*p == ' ' || *p == '\t' || *p == '\r' || *p == '\n')) ++p;
    }

    static int hex_val(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
        if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
        return -1;
    }

    static void append_utf8(std::string& out, uint32_t cp) {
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

    bool parse_string(std::string& out) {
        skip_ws();
        if (p >= end || *p != '"') return false;
        ++p;
        out.clear();
        while (p < end) {
            char c = *p++;
            if (c == '"') return true;
            if (c == '\\') {
                if (p >= end) return false;
                char e = *p++;
                switch (e) {
                    case '"':  out.push_back('"');  break;
                    case '\\': out.push_back('\\'); break;
                    case '/':  out.push_back('/');  break;
                    case 'b':  out.push_back('\b'); break;
                    case 'f':  out.push_back('\f'); break;
                    case 'n':  out.push_back('\n'); break;
                    case 'r':  out.push_back('\r'); break;
                    case 't':  out.push_back('\t'); break;
                    case 'u': {
                        if (p + 4 > end) return false;
                        int h0 = hex_val(p[0]), h1 = hex_val(p[1]), h2 = hex_val(p[2]), h3 = hex_val(p[3]);
                        if (h0 < 0 || h1 < 0 || h2 < 0 || h3 < 0) return false;
                        uint32_t u = static_cast<uint32_t>((h0 << 12) | (h1 << 8) | (h2 << 4) | h3);
                        p += 4;
                        // Handle UTF-16 surrogate pairs
                        if (u >= 0xD800u && u <= 0xDBFFu && p + 6 <= end && p[0] == '\\' && p[1] == 'u') {
                            int l0 = hex_val(p[2]), l1 = hex_val(p[3]), l2 = hex_val(p[4]), l3 = hex_val(p[5]);
                            if (l0 >= 0 && l1 >= 0 && l2 >= 0 && l3 >= 0) {
                                uint32_t u2 = static_cast<uint32_t>((l0 << 12) | (l1 << 8) | (l2 << 4) | l3);
                                if (u2 >= 0xDC00u && u2 <= 0xDFFFu) {
                                    u = 0x10000u + (((u - 0xD800u) << 10) | (u2 - 0xDC00u));
                                    p += 6;
                                }
                            }
                        }
                        append_utf8(out, u);
                        break;
                    }
                    default:
                        return false;
                }
            } else {
                out.push_back(c);
            }
        }
        return false;
    }

    // Skips one complete JSON value and returns its exact raw slice [start, end).
    bool capture_raw_value(const char*& v_start, const char*& v_end) {
        skip_ws();
        if (p >= end) return false;
        v_start = p;
        char c = *p;
        if (c == '"') {
            std::string dummy;
            if (!parse_string(dummy)) return false;
            v_end = p;
            return true;
        }
        if (c == '{' || c == '[') {
            char open_ch = c;
            char close_ch = (c == '{') ? '}' : ']';
            int depth = 1;
            ++p;
            while (p < end && depth > 0) {
                char ch = *p++;
                if (ch == '"') {
                    while (p < end) {
                        char sc = *p++;
                        if (sc == '\\' && p < end) { ++p; continue; }
                        if (sc == '"') break;
                    }
                } else if (ch == open_ch) {
                    ++depth;
                } else if (ch == close_ch) {
                    --depth;
                }
            }
            if (depth != 0) return false;
            v_end = p;
            return true;
        }
        // primitive: number, true, false, null
        while (p < end && *p != ',' && *p != ']' && *p != '}' &&
               *p != ' ' && *p != '\t' && *p != '\r' && *p != '\n') {
            ++p;
        }
        v_end = p;
        return v_end > v_start;
    }
};

void emit_string_node(const std::string& s, bool use_jp_lex, std::vector<uint8_t>& out) {
    if (use_jp_lex && !s.empty() &&
        jp_lex_is_shorter(reinterpret_cast<const uint8_t*>(s.data()), s.size())) {
        std::vector<uint8_t> enc = jp_lex_encode_vec(s.data(), s.size());
        out.push_back(kAstJpLexStr);
        push_uleb(out, static_cast<uint32_t>(enc.size()));
        out.insert(out.end(), enc.begin(), enc.end());
    } else {
        out.push_back(kAstUtf8Str);
        push_uleb(out, static_cast<uint32_t>(s.size()));
        out.insert(out.end(), s.begin(), s.end());
    }
}

void emit_raw_fallback(const char* start, const char* end, std::vector<uint8_t>& out) {
    out.push_back(kAstRawJsonFallback);
    const size_t n = static_cast<size_t>(end - start);
    push_uleb(out, static_cast<uint32_t>(n));
    out.insert(out.end(), reinterpret_cast<const uint8_t*>(start), reinterpret_cast<const uint8_t*>(end));
}

bool encode_node(JsonCursor& cur, YomitanSchema& schema, bool use_jp_lex,
                 std::vector<uint8_t>& out, int depth) {
    cur.skip_ws();
    if (cur.p >= cur.end || depth > 48) return false;

    const char c = *cur.p;
    if (c == 'n' && cur.p + 4 <= cur.end && std::memcmp(cur.p, "null", 4) == 0) {
        cur.p += 4;
        out.push_back(kAstNull);
        return true;
    }
    if (c == '"') {
        std::string s;
        if (!cur.parse_string(s)) return false;
        emit_string_node(s, use_jp_lex, out);
        return true;
    }
    if (c == '[') {
        const char* arr_start = cur.p;
        ++cur.p;
        cur.skip_ws();
        // Collect child slices first so we know exact count before emitting ARRAY header
        std::vector<std::vector<uint8_t>> children;
        if (cur.p < cur.end && *cur.p == ']') {
            ++cur.p;
        } else {
            while (cur.p < cur.end) {
                std::vector<uint8_t> child;
                if (!encode_node(cur, schema, use_jp_lex, child, depth + 1)) {
                    // Fallback entire array if malformed
                    cur.p = arr_start;
                    const char *vs = nullptr, *ve = nullptr;
                    if (!cur.capture_raw_value(vs, ve)) return false;
                    emit_raw_fallback(vs, ve, out);
                    return true;
                }
                children.push_back(std::move(child));
                cur.skip_ws();
                if (cur.p < cur.end && *cur.p == ',') {
                    ++cur.p;
                } else if (cur.p < cur.end && *cur.p == ']') {
                    ++cur.p;
                    break;
                } else {
                    return false;
                }
            }
        }
        out.push_back(kAstArray);
        push_uleb(out, static_cast<uint32_t>(children.size()));
        for (const auto& ch : children) out.insert(out.end(), ch.begin(), ch.end());
        return true;
    }
    if (c == '{') {
        const char* obj_start = cur.p;
        ++cur.p;
        cur.skip_ws();

        bool has_type_sc = false;
        bool has_tag = false;
        bool has_style = false;
        bool has_data = false;
        bool has_content = false;
        bool has_unknown = false;

        std::string tag_str, style_raw, data_raw;
        std::pair<const char*, const char*> content_span{nullptr, nullptr};
        int field_count = 0;

        if (cur.p < cur.end && *cur.p == '}') {
            ++cur.p;
        } else {
            while (cur.p < cur.end) {
                std::string key;
                if (!cur.parse_string(key)) { has_unknown = true; break; }
                cur.skip_ws();
                if (cur.p >= cur.end || *cur.p != ':') { has_unknown = true; break; }
                ++cur.p;
                const char *vs = nullptr, *ve = nullptr;
                if (!cur.capture_raw_value(vs, ve)) { has_unknown = true; break; }
                ++field_count;

                if (key == "type") {
                    JsonCursor sc{vs, ve};
                    std::string tval;
                    if (sc.parse_string(tval) && tval == "structured-content") has_type_sc = true;
                    else has_unknown = true;
                } else if (key == "tag") {
                    JsonCursor sc{vs, ve};
                    if (sc.parse_string(tag_str)) has_tag = true;
                    else has_unknown = true;
                } else if (key == "style") {
                    style_raw.assign(vs, ve);
                    has_style = true;
                } else if (key == "data") {
                    data_raw.assign(vs, ve);
                    has_data = true;
                } else if (key == "content") {
                    content_span = {vs, ve};
                    has_content = true;
                } else {
                    has_unknown = true;
                }

                cur.skip_ws();
                if (cur.p < cur.end && *cur.p == ',') {
                    ++cur.p;
                } else if (cur.p < cur.end && *cur.p == '}') {
                    ++cur.p;
                    break;
                } else {
                    has_unknown = true;
                    break;
                }
            }
        }

        // Case 1: {"type":"structured-content","content":...}
        if (!has_unknown && has_type_sc && has_content && field_count == 2) {
            out.push_back(kAstScWrapper);
            JsonCursor sub{content_span.first, content_span.second};
            if (!encode_node(sub, schema, use_jp_lex, out, depth + 1)) {
                emit_raw_fallback(content_span.first, content_span.second, out);
            }
            return true;
        }

        // Case 2: Standard HTML structured-content element {tag, [style], [data], [content]}
        if (!has_unknown && has_tag && !has_type_sc) {
            const uint32_t tag_id = schema.intern_tag(tag_str);
            const uint32_t style_id = has_style ? schema.intern_style(style_raw) : 0;
            const uint32_t data_id = has_data ? schema.intern_data(data_raw) : 0;

            if (tag_id <= kAstCompactMaxTag) {
                uint8_t op = static_cast<uint8_t>(
                    kAstCompactBase + (tag_id << 3) +
                    (has_style ? 4u : 0u) + (has_data ? 2u : 0u) + (has_content ? 1u : 0u));
                out.push_back(op);
            } else {
                out.push_back(kAstElemExt);
                uint8_t mask = 1u | (has_style ? 2u : 0u) | (has_data ? 4u : 0u) | (has_content ? 8u : 0u);
                out.push_back(mask);
                push_uleb(out, tag_id);
            }
            if (has_style) push_uleb(out, style_id);
            if (has_data) push_uleb(out, data_id);
            if (has_content) {
                JsonCursor sub{content_span.first, content_span.second};
                if (!encode_node(sub, schema, use_jp_lex, out, depth + 1)) {
                    emit_raw_fallback(content_span.first, content_span.second, out);
                }
            }
            return true;
        }

        // Case 3: Any exotic/image/link/custom JSON object -> 100% lossless RAW_JSON_FALLBACK!
        cur.p = obj_start;
        const char *vs = nullptr, *ve = nullptr;
        if (!cur.capture_raw_value(vs, ve)) return false;
        emit_raw_fallback(vs, ve, out);
        return true;
    }

    // Number / boolean -> lossless raw fallback
    const char *vs = nullptr, *ve = nullptr;
    if (!cur.capture_raw_value(vs, ve)) return false;
    emit_raw_fallback(vs, ve, out);
    return true;
}

}  // namespace

uint32_t YomitanSchema::intern_tag(const std::string& s) {
    return intern_impl(tag_table, tag_map, s);
}
uint32_t YomitanSchema::intern_style(const std::string& s) {
    return intern_impl(style_table, style_map, s);
}
uint32_t YomitanSchema::intern_data(const std::string& s) {
    return intern_impl(data_table, data_map, s);
}
uint32_t YomitanSchema::intern_def_tag(const std::string& s) {
    return intern_impl(def_tag_table, def_tag_map, s);
}

void YomitanSchema::serialize(std::vector<uint8_t>& out) const {
    push_str(out, title);
    push_str(out, revision);
    out.push_back(monolingual ? 1 : 0);
    out.push_back(format);

    auto write_table = [&](const std::vector<std::string>& tbl) {
        push_uleb(out, static_cast<uint32_t>(tbl.size()));
        for (const auto& s : tbl) push_str(out, s);
    };
    write_table(tag_table);
    write_table(style_table);
    write_table(data_table);
    write_table(def_tag_table);
}

bool YomitanSchema::deserialize(const uint8_t* data, size_t len) {
    const uint8_t* ptr = data;
    const uint8_t* end = data + len;

    if (!read_str(ptr, end, title)) return false;
    if (!read_str(ptr, end, revision)) return false;
    if (ptr + 2 > end) return false;
    monolingual = (*ptr++ != 0);
    format = *ptr++;

    auto read_table = [&](std::vector<std::string>& tbl) -> bool {
        uint32_t cnt = 0;
        if (!read_uleb128(ptr, end, cnt)) return false;
        tbl.clear();
        tbl.resize(cnt);
        for (uint32_t i = 0; i < cnt; ++i) {
            if (!read_str(ptr, end, tbl[i])) return false;
        }
        return true;
    };
    return read_table(tag_table) && read_table(style_table) &&
           read_table(data_table) && read_table(def_tag_table);
}

void yomitan_ast_encode_json(
    const char* json,
    size_t json_len,
    YomitanSchema& schema,
    bool use_jp_lex,
    std::vector<uint8_t>& out) {
    if (!json || json_len == 0) {
        out.push_back(kAstNull);
        return;
    }
    const size_t before = out.size();
    JsonCursor cur{json, json + json_len};
    if (!encode_node(cur, schema, use_jp_lex, out, 0)) {
        out.resize(before);
        emit_raw_fallback(json, json + json_len, out);
    }
}

bool yomitan_ast_decode_to_json(
    const uint8_t*& ptr,
    const uint8_t* end,
    const YomitanSchema& schema,
    std::string& out_json) {
    if (ptr >= end) return false;
    const uint8_t op = *ptr++;

    if (op == kAstNull) {
        out_json += "null";
        return true;
    }
    if (op == kAstUtf8Str) {
        uint32_t len = 0;
        if (!read_uleb128(ptr, end, len) || static_cast<size_t>(end - ptr) < len) return false;
        append_json_string(out_json, reinterpret_cast<const char*>(ptr), len);
        ptr += len;
        return true;
    }
    if (op == kAstJpLexStr) {
        uint32_t len = 0;
        if (!read_uleb128(ptr, end, len) || static_cast<size_t>(end - ptr) < len) return false;
        std::string utf8 = jp_lex_decode_str(ptr, len);
        ptr += len;
        append_json_string(out_json, utf8.data(), utf8.size());
        return true;
    }
    if (op == kAstRawJsonFallback) {
        uint32_t len = 0;
        if (!read_uleb128(ptr, end, len) || static_cast<size_t>(end - ptr) < len) return false;
        out_json.append(reinterpret_cast<const char*>(ptr), len);
        ptr += len;
        return true;
    }
    if (op == kAstArray) {
        uint32_t cnt = 0;
        if (!read_uleb128(ptr, end, cnt)) return false;
        out_json.push_back('[');
        for (uint32_t i = 0; i < cnt; ++i) {
            if (i > 0) out_json.push_back(',');
            if (!yomitan_ast_decode_to_json(ptr, end, schema, out_json)) return false;
        }
        out_json.push_back(']');
        return true;
    }
    if (op == kAstScWrapper) {
        out_json += "{\"type\":\"structured-content\",\"content\":";
        if (!yomitan_ast_decode_to_json(ptr, end, schema, out_json)) return false;
        out_json.push_back('}');
        return true;
    }

    // Element node (compact 0x10..0x7F or extended 0x05)
    uint32_t tag_id = 0;
    bool has_tag = false, has_style = false, has_data = false, has_content = false;
    if (op >= kAstCompactBase && op <= 0x7Fu) {
        uint8_t d = static_cast<uint8_t>(op - kAstCompactBase);
        tag_id = d >> 3;
        has_tag = true;
        has_style = ((d >> 2) & 1u) != 0;
        has_data = ((d >> 1) & 1u) != 0;
        has_content = (d & 1u) != 0;
    } else if (op == kAstElemExt) {
        if (ptr >= end) return false;
        uint8_t mask = *ptr++;
        has_tag = (mask & 1u) != 0;
        has_style = (mask & 2u) != 0;
        has_data = (mask & 4u) != 0;
        has_content = (mask & 8u) != 0;
        if (has_tag && !read_uleb128(ptr, end, tag_id)) return false;
    } else {
        return false;
    }

    out_json.push_back('{');
    bool first = true;
    auto sep = [&]() { if (!first) out_json.push_back(','); first = false; };

    if (has_tag) {
        if (tag_id >= schema.tag_table.size()) return false;
        sep();
        out_json += "\"tag\":";
        append_json_string(out_json, schema.tag_table[tag_id].data(), schema.tag_table[tag_id].size());
    }
    if (has_style) {
        uint32_t sid = 0;
        if (!read_uleb128(ptr, end, sid) || sid >= schema.style_table.size()) return false;
        sep();
        out_json += "\"style\":";
        out_json += schema.style_table[sid];
    }
    if (has_data) {
        uint32_t did = 0;
        if (!read_uleb128(ptr, end, did) || did >= schema.data_table.size()) return false;
        sep();
        out_json += "\"data\":";
        out_json += schema.data_table[did];
    }
    if (has_content) {
        sep();
        out_json += "\"content\":";
        if (!yomitan_ast_decode_to_json(ptr, end, schema, out_json)) return false;
    }
    out_json.push_back('}');
    return true;
}

}  // namespace gdict
}  // namespace gaku
