#include "gaku_native/jp_lex.h"
#include "gaku_native/mca_markers.h"

namespace gaku {
namespace gdict {

size_t jp_lex_encode(const uint8_t* GAKU_RESTRICT utf8, size_t utf8_len, uint8_t* GAKU_RESTRICT out) {
    if (!utf8 || !out || utf8_len == 0) return 0;

    const uint8_t* p = utf8;
    const uint8_t* const end = utf8 + utf8_len;
    uint8_t* dst = out;

    while (p < end) {
        GAKU_MCA_BEGIN("jp_lex_encode_step");
        const uint8_t b0 = *p;
        uint32_t cp = 0;

        // Fast path: 3-byte UTF-8 (covers 100% of Hiragana, Katakana, JP punct, and CJK BMP!)
        if (GAKU_LIKELY((b0 & 0xF0u) == 0xE0u && p + 3 <= end)) {
            cp = (static_cast<uint32_t>(b0 & 0x0Fu) << 12) |
                 (static_cast<uint32_t>(p[1] & 0x3Fu) << 6) |
                 static_cast<uint32_t>(p[2] & 0x3Fu);
            p += 3;

            // Hot Japanese ranges first (branch-predicted)
            if (cp >= 0x4E00u && cp <= 0x9AFFu) {
                const uint32_t d = cp - 0x4E00u;
                dst[0] = static_cast<uint8_t>(0xB1u + (d >> 8));
                dst[1] = static_cast<uint8_t>(d & 0xFFu);
                dst += 2;
            } else if (cp >= 0x3041u && cp <= 0x3096u) {
                *dst++ = static_cast<uint8_t>(0x01u + (cp - 0x3041u));
            } else if (cp >= 0x30A1u && cp <= 0x30F6u) {
                *dst++ = static_cast<uint8_t>(0x58u + (cp - 0x30A1u));
            } else if (cp == 0x30FCu) {
                *dst++ = 0xAFu;
            } else if (cp >= 0x3097u && cp <= 0x30A0u) {
                dst[0] = 0x57u;
                dst[1] = static_cast<uint8_t>(cp - 0x3097u);
                dst += 2;
            } else if (cp >= 0x30F7u && cp <= 0x30FBu) {
                dst[0] = 0xAEu;
                dst[1] = static_cast<uint8_t>(cp - 0x30F7u);
                dst += 2;
            } else if (cp < 0x3041u) {
                dst[0] = 0x00u;
                dst[1] = static_cast<uint8_t>(cp >> 8);
                dst[2] = static_cast<uint8_t>(cp & 0xFFu);
                dst += 3;
            } else if (cp <= 0x4DFFu) {
                dst[0] = 0xB0u;
                dst[1] = static_cast<uint8_t>(cp >> 8);
                dst[2] = static_cast<uint8_t>(cp & 0xFFu);
                dst += 3;
            } else {
                // U+9B00..U+FFFF
                dst[0] = 0xFEu;
                dst[1] = static_cast<uint8_t>(cp >> 8);
                dst[2] = static_cast<uint8_t>(cp & 0xFFu);
                dst += 3;
            }
            GAKU_MCA_END("jp_lex_encode_step");
            continue;
        }

        if (b0 < 0x80u) {
            cp = b0;
            p += 1;
            dst[0] = 0x00u;
            dst[1] = 0x00u;
            dst[2] = static_cast<uint8_t>(cp);
            dst += 3;
        } else if ((b0 & 0xE0u) == 0xC0u && p + 2 <= end) {
            cp = (static_cast<uint32_t>(b0 & 0x1Fu) << 6) | static_cast<uint32_t>(p[1] & 0x3Fu);
            p += 2;
            dst[0] = 0x00u;
            dst[1] = static_cast<uint8_t>(cp >> 8);
            dst[2] = static_cast<uint8_t>(cp & 0xFFu);
            dst += 3;
        } else if ((b0 & 0xF8u) == 0xF0u && p + 4 <= end) {
            cp = (static_cast<uint32_t>(b0 & 0x07u) << 18) |
                 (static_cast<uint32_t>(p[1] & 0x3Fu) << 12) |
                 (static_cast<uint32_t>(p[2] & 0x3Fu) << 6) |
                 static_cast<uint32_t>(p[3] & 0x3Fu);
            p += 4;
            dst[0] = 0xFFu;
            dst[1] = static_cast<uint8_t>((cp >> 16) & 0xFFu);
            dst[2] = static_cast<uint8_t>((cp >> 8) & 0xFFu);
            dst[3] = static_cast<uint8_t>(cp & 0xFFu);
            dst += 4;
        } else {
            // Malformed byte fallback: preserve byte losslessly as U+00xx
            ++p;
            dst[0] = 0x00u;
            dst[1] = 0x00u;
            dst[2] = b0;
            dst += 3;
        }
    }

    return static_cast<size_t>(dst - out);
}

size_t jp_lex_decode(const uint8_t* GAKU_RESTRICT jplex, size_t jplex_len, uint8_t* GAKU_RESTRICT out) {
    if (!jplex || !out || jplex_len == 0) return 0;

    const uint8_t* p = jplex;
    const uint8_t* const end = jplex + jplex_len;
    uint8_t* dst = out;

    while (p < end) {
        GAKU_MCA_BEGIN("jp_lex_decode_step");
        const uint8_t b = *p++;
        uint32_t cp = 0;

        if (b >= 0xB1u && b <= 0xFDu) {
            // 2-byte CJK Unified Kanji (U+4E00..U+9AFF) -> 3-byte UTF-8
            if (GAKU_UNLIKELY(p >= end)) break;
            cp = 0x4E00u + (static_cast<uint32_t>(b - 0xB1u) << 8) + *p++;
            dst[0] = static_cast<uint8_t>(0xE0u | (cp >> 12));
            dst[1] = static_cast<uint8_t>(0x80u | ((cp >> 6) & 0x3Fu));
            dst[2] = static_cast<uint8_t>(0x80u | (cp & 0x3Fu));
            dst += 3;
            GAKU_MCA_END("jp_lex_decode_step");
            continue;
        }
        if (b >= 0x01u && b <= 0x56u) {
            // 1-byte Hiragana (U+3041..U+3096) -> 3-byte UTF-8
            cp = 0x3041u + (b - 0x01u);
            dst[0] = 0xE3u;
            dst[1] = static_cast<uint8_t>(0x80u | ((cp >> 6) & 0x3Fu));
            dst[2] = static_cast<uint8_t>(0x80u | (cp & 0x3Fu));
            dst += 3;
            continue;
        }
        if (b >= 0x58u && b <= 0xADu) {
            // 1-byte Katakana (U+30A1..U+30F6) -> 3-byte UTF-8
            cp = 0x30A1u + (b - 0x58u);
            dst[0] = 0xE3u;
            dst[1] = static_cast<uint8_t>(0x80u | ((cp >> 6) & 0x3Fu));
            dst[2] = static_cast<uint8_t>(0x80u | (cp & 0x3Fu));
            dst += 3;
            continue;
        }
        if (b == 0xAFu) {
            // U+30FC 'ー' -> E3 83 BC
            dst[0] = 0xE3u;
            dst[1] = 0x83u;
            dst[2] = 0xBCu;
            dst += 3;
            continue;
        }

        // Less frequent escape prefixes
        if (b == 0x57u) {
            if (p >= end) break;
            cp = 0x3097u + *p++;
        } else if (b == 0xAEu) {
            if (p >= end) break;
            cp = 0x30F7u + *p++;
        } else if (b == 0x00u || b == 0xB0u || b == 0xFEu) {
            if (p + 2 > end) break;
            cp = (static_cast<uint32_t>(p[0]) << 8) | static_cast<uint32_t>(p[1]);
            p += 2;
        } else {
            // 0xFF + u24be
            if (p + 3 > end) break;
            cp = (static_cast<uint32_t>(p[0]) << 16) |
                 (static_cast<uint32_t>(p[1]) << 8) |
                 static_cast<uint32_t>(p[2]);
            p += 3;
        }

        // General UTF-8 emit
        if (cp < 0x80u) {
            *dst++ = static_cast<uint8_t>(cp);
        } else if (cp < 0x800u) {
            dst[0] = static_cast<uint8_t>(0xC0u | (cp >> 6));
            dst[1] = static_cast<uint8_t>(0x80u | (cp & 0x3Fu));
            dst += 2;
        } else if (cp < 0x10000u) {
            dst[0] = static_cast<uint8_t>(0xE0u | (cp >> 12));
            dst[1] = static_cast<uint8_t>(0x80u | ((cp >> 6) & 0x3Fu));
            dst[2] = static_cast<uint8_t>(0x80u | (cp & 0x3Fu));
            dst += 3;
        } else {
            dst[0] = static_cast<uint8_t>(0xF0u | (cp >> 18));
            dst[1] = static_cast<uint8_t>(0x80u | ((cp >> 12) & 0x3Fu));
            dst[2] = static_cast<uint8_t>(0x80u | ((cp >> 6) & 0x3Fu));
            dst[3] = static_cast<uint8_t>(0x80u | (cp & 0x3Fu));
            dst += 4;
        }
    }

    return static_cast<size_t>(dst - out);
}

std::vector<uint8_t> jp_lex_encode_vec(const char* utf8, size_t len) {
    std::vector<uint8_t> out(len * 3 + 4);
    size_t n = jp_lex_encode(reinterpret_cast<const uint8_t*>(utf8), len, out.data());
    out.resize(n);
    return out;
}

std::string jp_lex_decode_str(const uint8_t* jplex, size_t len) {
    std::string out(len * 3 + 4, '\0');
    size_t n = jp_lex_decode(jplex, len, reinterpret_cast<uint8_t*>(out.data()));
    out.resize(n);
    return out;
}

bool jp_lex_is_shorter(const uint8_t* utf8, size_t len) {
    // Quick linear byte-savings estimator: ASCII costs +2 bytes, 3-byte JP kana/kanji saves 1..2 bytes.
    int32_t delta = 0;
    size_t i = 0;
    while (i < len) {
        uint8_t b = utf8[i];
        if (b < 0x80u) {
            delta += 2;
            i += 1;
        } else if ((b & 0xE0u) == 0xC0u) {
            delta += 1;
            i += 2;
        } else if ((b & 0xF0u) == 0xE0u && i + 3 <= len) {
            if (b == 0xE3u) delta -= 2;       // Kana (3B -> 1B)
            else if (b >= 0xE4u && b <= 0xE9u) delta -= 1;  // Kanji (3B -> 2B)
            i += 3;
        } else {
            i += 4;
        }
    }
    return delta < 0;
}

}  // namespace gdict
}  // namespace gaku
