package app.gaku.dictionary.sudachi

/** JNI surface of native/sudachi-jni (libgaku_sudachi.so). Only [SudachiTokenizer] calls these. */
internal object SudachiNative {
    /** Null when the library loaded; otherwise why it didn't (e.g. an ABI we don't ship). */
    val loadError: String? = try {
        System.loadLibrary("gaku_sudachi"); null
    } catch (t: Throwable) {
        t.message ?: t.javaClass.simpleName
    }

    /** Opens a system dictionary file on disk (stock .dic or compact .gsd); throws IllegalStateException on failure. */
    @JvmStatic external fun open(configPath: String?, resourceDir: String?, dicPath: String): Long

    /** Zero-copy mmap of a dictionary directly from an open file descriptor (e.g. APK AssetFileDescriptor). */
    @JvmStatic external fun openFd(
        configPath: String?,
        resourceDir: String?,
        fd: Int,
        offset: Long,
        length: Long,
    ): Long

    /**
     * Tokenizes [text] in Sudachi [mode] ('A'/'B'/'C'); [merged] applies the Jiten-style merge rules.
     * Returns records separated by U+001E with fields separated by U+001F (see native/sudachi-jni/src/lib.rs encode()).
     */
    @JvmStatic external fun tokenize(handle: Long, text: String, mode: Int, merged: Boolean): String

    @JvmStatic external fun close(handle: Long)
}
