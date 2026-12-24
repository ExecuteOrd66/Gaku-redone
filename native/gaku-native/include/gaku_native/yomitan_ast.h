#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <unordered_map>
#include <vector>

namespace gaku {
namespace gdict {

// =================================================================================================
// Yomitan Structured-Content Binary AST Bytecode (`GDK2`)
// =================================================================================================
// Opcodes (100% lossless round-trip of Yomitan v3 `definitions` JSON array):
//   0x00        : NULL
//   0x01        : UTF8_STR          [LEB128 len][utf8]
//   0x02        : JP_LEX_STR        [LEB128 len][jp-lex]
//   0x03        : ARRAY             [LEB128 count][child_0 .. child_{count-1}]
//   0x04        : SC_WRAPPER        {"type":"structured-content","content":<child>}
//   0x05        : ELEM_EXT          [u8 field_mask: bit0=tag_id, bit1=style_id, bit2=data_id,
//                                    bit3=content, bit4=extra_kv_raw] + present fields
//   0x06        : RAW_JSON_FALLBACK [LEB128 len][raw json utf8] (handles any exotic JSON value!)
//   0x10..0x7F  : ELEM_COMPACT      op = 0x10 + (tag_id << 3) | (has_style << 2) | (has_data << 1) | has_content
//                                   for tag_id in 0..13 (14 most common HTML tags)
// =================================================================================================

constexpr uint8_t kAstNull            = 0x00;
constexpr uint8_t kAstUtf8Str         = 0x01;
constexpr uint8_t kAstJpLexStr        = 0x02;
constexpr uint8_t kAstArray           = 0x03;
constexpr uint8_t kAstScWrapper       = 0x04;
constexpr uint8_t kAstElemExt         = 0x05;
constexpr uint8_t kAstRawJsonFallback = 0x06;
constexpr uint8_t kAstCompactBase     = 0x10;
constexpr uint8_t kAstCompactMaxTag   = 13;

struct YomitanSchema {
    std::string title;
    std::string revision;
    bool monolingual = false;
    uint8_t format = 3;

    std::vector<std::string> tag_table;
    std::vector<std::string> style_table;
    std::vector<std::string> data_table;
    std::vector<std::string> def_tag_table;

    // Builder-side interning maps (not serialized)
    std::unordered_map<std::string, uint32_t> tag_map;
    std::unordered_map<std::string, uint32_t> style_map;
    std::unordered_map<std::string, uint32_t> data_map;
    std::unordered_map<std::string, uint32_t> def_tag_map;

    uint32_t intern_tag(const std::string& s);
    uint32_t intern_style(const std::string& s);
    uint32_t intern_data(const std::string& s);
    uint32_t intern_def_tag(const std::string& s);

    void serialize(std::vector<uint8_t>& out) const;
    bool deserialize(const uint8_t* data, size_t len);
};

// Encodes a Yomitan JSON value (e.g., definitions array) into compact Binary AST bytecode,
// interning tags/styles/data into `schema` in a single pass. Always succeeds (falls back to
// kAstRawJsonFallback on malformed/exotic nodes for 100% losslessness).
void yomitan_ast_encode_json(
    const char* json,
    size_t json_len,
    YomitanSchema& schema,
    bool use_jp_lex,
    std::vector<uint8_t>& out);

// Reconstructs exact JSON string from Binary AST bytecode using `schema`.
bool yomitan_ast_decode_to_json(
    const uint8_t*& ptr,
    const uint8_t* end,
    const YomitanSchema& schema,
    std::string& out_json);

}  // namespace gdict
}  // namespace gaku
