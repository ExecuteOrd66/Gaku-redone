#pragma once

// Conditional LLVM-MCA region markers.
// Define GAKU_ENABLE_MCA_MARKERS=1 when emitting assembly for llvm-mca analysis
// so production object files stay free of asm barriers while MCA builds
// bracket the exact hot loops. Note: llvm-mca parses `# LLVM-MCA-BEGIN/END`
// across both x86_64 and AArch64 targets.
#if defined(GAKU_ENABLE_MCA_MARKERS) && GAKU_ENABLE_MCA_MARKERS
#define GAKU_MCA_BEGIN(name) __asm__ volatile("# LLVM-MCA-BEGIN " name ::: "memory")
#define GAKU_MCA_END(name)   __asm__ volatile("# LLVM-MCA-END " name ::: "memory")
#else
#define GAKU_MCA_BEGIN(name) ((void)0)
#define GAKU_MCA_END(name)   ((void)0)
#endif

#if defined(__GNUC__) || defined(__clang__)
#define GAKU_RESTRICT __restrict__
#define GAKU_NOINLINE __attribute__((noinline))
#define GAKU_ALWAYS_INLINE __attribute__((always_inline)) inline
#define GAKU_LIKELY(x)   __builtin_expect(!!(x), 1)
#define GAKU_UNLIKELY(x) __builtin_expect(!!(x), 0)
#else
#define GAKU_RESTRICT
#define GAKU_NOINLINE
#define GAKU_ALWAYS_INLINE inline
#define GAKU_LIKELY(x)   (x)
#define GAKU_UNLIKELY(x) (x)
#endif
