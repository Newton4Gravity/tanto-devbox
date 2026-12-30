#!/usr/bin/env bash
# Build pinned PRoot (+ ELF loader) for arm64-v8a and stage as jniLibs.
# Pin, license and rationale: docs/PINNED_PROOT.md. CI-only; the built
# binaries are gitignored and never committed.
set -euo pipefail

PROOT_VERSION="5.1.107.106"
PROOT_URL="https://github.com/termux/proot/archive/v${PROOT_VERSION}.zip"
PROOT_SHA256="e2c0731f03a8b8812217dd51a08e3cb88586ce96d461d1fd2789050509403cda"
TALLOC_VERSION="2.6.0"
TALLOC_URL="https://www.samba.org/ftp/talloc/talloc-${TALLOC_VERSION}.tar.gz"
TALLOC_SHA256="26e4cfaaf37ef924b453079fcc08ef5deb612caf6579b11fe29ebedd6f60d93d"
NDK_VERSION="27.2.12479018"
ANDROID_API=29 # == minSdk

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="$ROOT/tools/.proot-build"
OUT="$ROOT/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$WORK" "$OUT"

NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-${ANDROID_HOME:-}/ndk/$NDK_VERSION}}"
TOOLCHAIN="$NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$TOOLCHAIN/aarch64-linux-android${ANDROID_API}-clang"
for tool in "$CC" "$TOOLCHAIN/llvm-ar" "$TOOLCHAIN/llvm-strip" \
            "$TOOLCHAIN/llvm-objcopy" "$TOOLCHAIN/llvm-objdump" \
            "$TOOLCHAIN/llvm-readelf" "$TOOLCHAIN/llvm-nm"; do
  [ -x "$tool" ] || { echo "missing NDK tool: $tool (NDK $NDK_VERSION expected)"; exit 1; }
done
echo "NDK: $NDK_HOME"
command -v readelf >/dev/null || { echo "host readelf required (loader-info)"; exit 1; }

fetch() { # url sha256 dest
  curl -fsSL "$1" -o "$3"
  echo "$2  $3" | sha256sum -c -
}
fetch "$PROOT_URL" "$PROOT_SHA256" "$WORK/proot.zip"
fetch "$TALLOC_URL" "$TALLOC_SHA256" "$WORK/talloc.tar.gz"
rm -rf "$WORK/proot-$PROOT_VERSION" "$WORK/talloc-$TALLOC_VERSION"
(cd "$WORK" && unzip -q proot.zip && tar xzf talloc.tar.gz)
PROOT_SRC="$WORK/proot-$PROOT_VERSION"
TALLOC_SRC="$WORK/talloc-$TALLOC_VERSION"

# --- static talloc (single-file; avoids Samba waf) ---
# Minimal replace.h shim so talloc.c builds against bionic.
cat > "$TALLOC_SRC/replace.h" <<'EOF'
#ifndef REPLACE_H
#define REPLACE_H
#include <stdio.h>
#include <stdlib.h>
#include <stdarg.h>
#include <stdint.h>
#include <limits.h>
#include <string.h>
#include <stdbool.h>
#include <errno.h>
#include <unistd.h>
#include <sys/types.h>
#include <sys/auxv.h>
#define TALLOC_BUILD_VERSION_MAJOR 2
#define TALLOC_BUILD_VERSION_MINOR 6
#define TALLOC_BUILD_VERSION_RELEASE 0
#define HAVE_SYS_AUXV_H 1
#define HAVE_INTPTR_T 1
#define HAVE_VA_COPY 1
#define VALGRIND_MAKE_MEM_UNDEFINED(p, n) do { (void)(p); (void)(n); } while (0)
#define VALGRIND_MAKE_MEM_DEFINED(p, n)   do { (void)(p); (void)(n); } while (0)
#define VALGRIND_MAKE_MEM_NOACCESS(p, n)  do { (void)(p); (void)(n); } while (0)
#ifndef ZERO_STRUCT
#define ZERO_STRUCT(x) memset((char *)&(x), 0, sizeof(x))
#endif
#ifndef discard_const
#define discard_const(ptr) ((void *)((uintptr_t)(ptr)))
#endif
#ifndef MIN
#define MIN(a, b) ((a) < (b) ? (a) : (b))
#endif
#ifndef MAX
#define MAX(a, b) ((a) > (b) ? (a) : (b))
#endif
#define HAVE_CONSTRUCTOR_ATTRIBUTE 1
/* talloc 2.6.0 calls memset_explicit() unconditionally, but bionic
 * only declares/exports it from API 34 and we target API 29
 * (minSdk): the 2026-12-29 CI run failed here and the failure was
 * hidden by a pipe without pipefail (false-green, PRoot missing
 * from the APK). Polyfill with memset + compiler barrier, the same
 * shape as bionic's own implementation, so no API-34 symbol is
 * referenced. */
#if defined(__ANDROID__) && defined(__ANDROID_API__) && __ANDROID_API__ < 34
static inline void *memset_explicit(void *dst, int ch, size_t n) {
  void *result = memset(dst, ch, n);
  __asm__ __volatile__("" : : "r"(dst) : "memory");
  return result;
}
#endif
#endif
EOF
# -Werror=implicit-function-declaration: a missing libc declaration
# (like memset_explicit above) must fail the build, never warn-and-link.
"$CC" -c "$TALLOC_SRC/talloc.c" -o "$WORK/talloc.o" -I"$TALLOC_SRC" \
  -fPIC -O2 -Wall -std=gnu99 -Werror=implicit-function-declaration \
  -DHAVE_STDARG_H=1 -DHAVE_VA_COPY=1 -DHAVE_UNISTD_H=1 -DHAVE_INTPTR_T=1
"$TOOLCHAIN/llvm-ar" rcs "$WORK/libtalloc.a" "$WORK/talloc.o"

# --- proot + loader ---
# Only local patch: drop the 32-bit loader. The guest is pure arm64 and
# the target device has no 32-bit userspace; building loader-m32 needs a
# 32-bit ARM toolchain the aarch64 NDK clang driver does not provide.
sed -i '/#define HAS_LOADER_32BIT/d' "$PROOT_SRC/src/arch.h"
! grep -q HAS_LOADER_32BIT "$PROOT_SRC/src/arch.h"

# PROOT_UNBUNDLE_LOADER: compile-time placeholder only. At runtime the app
# sets PROOT_LOADER=<nativeLibraryDir>/libproot-loader.so, which takes
# precedence; without unbundling, PRoot extracts its embedded loader into
# writable storage where W^X forbids exec. libandroid-shmem is NOT linked
# (no PROOT_WITH_LIBANDROID_SHMEM): guest SysV shm is unsupported for now.
CPPFLAGS="-I$TALLOC_SRC" CFLAGS="-O2 -fPIE" LDFLAGS="-pie -L$WORK -ltalloc -Wl,-z,noexecstack -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384" make -C "$PROOT_SRC/src" -j"$(nproc)" V=1 \
  CC="$CC" \
  STRIP="$TOOLCHAIN/llvm-strip" \
  OBJCOPY="$TOOLCHAIN/llvm-objcopy" \
  OBJDUMP="$TOOLCHAIN/llvm-objdump" \
  PROOT_UNBUNDLE_LOADER=/nonexistent/tanto-proot \
    VERSION="$PROOT_VERSION" \
    proot loader/loader

# Fail closed on nm itself: `llvm-nm | grep -q` in an if-condition
# treats an nm error (unreadable/corrupt binary, no symbols) the
# same as "pattern absent" and sails through. Capture first, check
# nm's own exit, only then grep the captured output.
NM_SYMBOLS="$WORK/proot-symbols.txt"
if ! "$TOOLCHAIN/llvm-nm" "$PROOT_SRC/src/proot" > "$NM_SYMBOLS"; then
  echo "llvm-nm failed on built proot; cannot verify embedded loader absence"
  exit 1
fi
if grep -q '_binary_loader' "$NM_SYMBOLS"; then
  echo "embedded loader symbols present despite PROOT_UNBUNDLE_LOADER"
  exit 1
fi
install -m 0755 "$PROOT_SRC/src/proot" "$OUT/libproot.so"
install -m 0755 "$PROOT_SRC/src/loader/loader" "$OUT/libproot-loader.so"
"$TOOLCHAIN/llvm-strip" "$OUT/libproot.so" "$OUT/libproot-loader.so"
# Fail closed: both outputs must exist and be non-empty. A green
# build without PRoot bundled is the exact false-green this guards.
for f in "$OUT/libproot.so" "$OUT/libproot-loader.so"; do
  [ -s "$f" ] || { echo "missing or empty PRoot output: $f"; exit 1; }
done
# No reference to the API-34 memset_explicit may survive the polyfill.
# Same fail-closed shape as above: nm error != symbol absent.
NM_UNDEFINED="$WORK/libproot-undefined.txt"
if ! "$TOOLCHAIN/llvm-nm" -u "$OUT/libproot.so" > "$NM_UNDEFINED"; then
  echo "llvm-nm -u failed on libproot.so; cannot verify memset_explicit absence"
  exit 1
fi
if grep -q 'memset_explicit' "$NM_UNDEFINED"; then
  echo "libproot.so references memset_explicit (API 34) but minSdk is $ANDROID_API"
  exit 1
fi

# --- verify: arch, 16 KB LOAD alignment, hashes for BUILD_INFO ---
for f in "$OUT/libproot.so" "$OUT/libproot-loader.so"; do
  "$TOOLCHAIN/llvm-readelf" -h "$f" | grep -q 'AArch64' || {
    echo "not AArch64: $f"; exit 1; }
  echo "== $f"
  "$TOOLCHAIN/llvm-readelf" -lW "$f" | grep -E 'LOAD' || true
  sha256sum "$f"
done
# libproot.so must be 16 KB-page aligned (Pixel / Android 15+).
if "$TOOLCHAIN/llvm-readelf" -lW "$OUT/libproot.so" | grep LOAD | grep -qvE '0x4000$|0x10000$'; then
  echo "libproot.so LOAD segment not 16 KB aligned"; exit 1
fi
echo "proot $PROOT_VERSION staged in $OUT"
