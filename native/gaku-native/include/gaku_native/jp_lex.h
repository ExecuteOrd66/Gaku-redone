#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace gaku {
namespace gdict {

// =================================================================================================
// `JP-Lex` (`JPK1`) — Order-Preserving Compact Japanese String Encoding
// =================================================================================================
// 100% lossless, prefix-free, and strictly Unicode codepoint order-preserving:
//   memcmp(jp_lex_encode(a), jp_lex_encode(b)) == strcmp(a, b) for ALL valid UTF-8 strings!
//
// Byte mapping:
//   U+0000..U+3040 -> 0x00 + u16be(cp)                         (3 B)
//   U+3041..U+3096 -> 0x01..0x56 (Hiragana, 86 chars)          (1 B — 3x smaller than UTF-8!)
//   U+3097..U+30A0 -> 0x57 + u8(cp - 0x3097)                   (2 B)
//   U+30A1..U+30F6 -> 0x58..0xAD (Katakana, 86 chars)          (1 B — 3x smaller than UTF-8!)
//   U+30F7..U+30FB -> 0xAE + u8(cp - 0x30F7)                   (2 B)
//   U+30FC ('ー')  -> 0xAF                                     (1 B — 3x smaller than UTF-8!)
//   U+30FD..U+4DFF -> 0xB0 + u16be(cp)                         (3 B)
//   U+4E00..U+9AFF -> (0xB1 + ((cp-0x4E00)>>8)) + u8(lo)       (2 B — 1.5x smaller; 99.6% JP kanji!)
//   U+9B00..U+FFFF -> 0xFE + u16be(cp)                         (3 B)
//   >= U+10000     -> 0xFF + u24be(cp)                         (4 B)
// =================================================================================================

// Worst-case encoded size is 3 * utf8_len (all ASCII). Caller may allocate utf8_len * 3 bytes.
size_t jp_lex_encode(const uint8_t* utf8, size_t utf8_len, uint8_t* out);

// Worst-case decoded UTF-8 size is 3 * jplex_len (all 1-byte kana -> 3-byte UTF-8).
size_t jp_lex_decode(const uint8_t* jplex, size_t jplex_len, uint8_t* out);

// Convenience std::string / std::vector wrappers
std::vector<uint8_t> jp_lex_encode_vec(const char* utf8, size_t len);
std::string jp_lex_decode_str(const uint8_t* jplex, size_t len);

// Fast heuristic: returns true if JP-Lex encoding is strictly shorter than raw UTF-8
// (ideal for adaptive UTF8 vs JP-Lex node tagging in Yomitan Binary AST!).
bool jp_lex_is_shorter(const uint8_t* utf8, size_t len);

}  // namespace gdict
}  // namespace gaku
