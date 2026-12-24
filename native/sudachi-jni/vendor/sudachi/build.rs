use std::path::PathBuf;

fn main() {
    let manifest_dir = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").unwrap());
    // Reuse Gaku-redone's single-file amalgamated zstd 1.5.7 source (read-only).
    let zstd_dir = manifest_dir.join("../../../gaku-native/third_party/zstd");
    let zstd_c = zstd_dir.join("zstd.c");
    assert!(
        zstd_c.is_file(),
        "vendored zstd.c not found at {}",
        zstd_c.display()
    );

    println!("cargo:rerun-if-changed={}", zstd_c.display());

    let mut build = cc::Build::new();
    build
        .file(&zstd_c)
        .include(&zstd_dir)
        .opt_level_str("s")
        .define("ZSTD_STRIP_ERROR_STRINGS", "1")
        .define("ZSTD_LEGACY_SUPPORT", "0")
        .define("ZSTD_DISABLE_ASM", "1")
        .define("ZSTD_TRACE", "0")
        .flag_if_supported("-ffunction-sections")
        .flag_if_supported("-fdata-sections")
        .flag_if_supported("-fno-unwind-tables")
        .flag_if_supported("-fno-asynchronous-unwind-tables")
        .flag_if_supported("-fvisibility=hidden")
        .warnings(false);

    build.compile("zstd_dec");
}
