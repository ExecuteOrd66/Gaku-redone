#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace gaku {

enum class KirinGeneration : int32_t {
    NON_KIRIN = 0,
    KIRIN_980 = 1,
    KIRIN_990 = 2,
    KIRIN_9000 = 3,
    KIRIN_9000S = 4,
    KIRIN_9010 = 5,
    KIRIN_9020 = 6,
    KIRIN_9030 = 7,
    KIRIN_OTHER = 8,
};

struct CpuCoreTopology {
    int32_t cpu_id = 0;
    int32_t physical_package_id = 0;
    int32_t core_id = 0;       // Identical across 2-way SMT sibling threads (e.g. Taishan V120/V121)
    uint64_t max_freq_khz = 0; // From cpufreq/cpuinfo_max_freq
};

struct IsaFeatures {
    bool fp16 = false;     // asimdhp / fphp
    bool dotprod = false;  // asimddp
    bool i8mm = false;     // i8mm
    bool sve2 = false;     // sve2
};

struct TopologySummary {
    int32_t logical_cores = 0;
    int32_t physical_cores = 0;
    int32_t physical_big_cores = 0;
    int32_t recommended_threads = 4;
    bool    has_smt = false;
};

struct HardwareCapabilities {
    std::string platform;          // ro.board.platform
    std::string soc_model;         // ro.soc.model
    std::string chipname;          // ro.hardware.chipname
    std::string emui_api_level;    // ro.build.hw_emui_api_level
    std::string harmony_version;   // hw_sc.build.platform.version

    bool            is_kirin = false;
    KirinGeneration kirin_gen = KirinGeneration::NON_KIRIN;

    IsaFeatures     isa{};
    TopologySummary topology{};

    bool has_ai_client = false;          // libai_client.so
    bool has_hiai = false;               // libhiai.so
    bool has_hiai_hcl_runtime = false;   // libhiai_hcl_model_runtime.so
    bool has_opencl = false;             // libOpenCL.so
};

// Pure testable parsers (used both at runtime and in host unit tests for Kirin SMT topologies).
KirinGeneration classify_kirin_soc(
    const std::string& platform,
    const std::string& soc_model,
    const std::string& chipname);

const char* kirin_generation_name(KirinGeneration gen);

IsaFeatures parse_cpuinfo_isa_features(const std::string& cpuinfo_text);

// Deduplicates SMT sibling threads via (physical_package_id, core_id) and classifies
// physical big/mid cores by max_freq_khz (accurately reporting physical_big_cores = 4 on
// Kirin 9000S/9010/9020 12-thread Taishan SMT!).
TopologySummary analyze_cpu_topology(const std::vector<CpuCoreTopology>& cores, bool is_kirin);

// Probes current device via __system_property_get (Android), /proc/cpuinfo, /sys/devices/system/cpu,
// and safe dlopen(..., RTLD_LAZY | RTLD_LOCAL) (never hard-linked!).
HardwareCapabilities probe_hardware_capabilities();

// Serializes HardwareCapabilities to compact JSON for JNI / Kotlin Diagnostics UI.
std::string hardware_capabilities_to_json(const HardwareCapabilities& caps);

}  // namespace gaku
