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
            "$TOOLCHAIN/llvm-readelf"; do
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
#endif
EOF
"$CC" -c "$TALLOC_SRC/talloc.c" -o "$WORK/talloc.o" -I"$TALLOC_SRC" \
  -fPIC -O2 -Wall -std=gnu99 \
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
make -C "$PROOT_SRC/src" -j"$(nproc)" \
  CC="$CC" \
  STRIP="$TOOLCHAIN/llvm-strip" \
  OBJCOPY="$TOOLCHAIN/llvm-objcopy" \
  OBJDUMP="$TOOLCHAIN/llvm-objdump" \
  PROOT_UNBUNDLE_LOADER=/nonexistent/tanto-proot \
  CPPFLAGS="-D_FILE_OFFSET_BITS=64 -D_GNU_SOURCE -I. -DARG_MAX=131072 -DVERSION=\\\"$PROOT_VERSION\\\" -I$TALLOC_SRC" \
  CFLAGS="-O2 -Wall -Wextra -fPIE" \
  LDFLAGS="-pie -L$WORK -ltalloc -Wl,-z,noexecstack -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384" \
  proot loader/loader

install -m 0755 "$PROOT_SRC/src/proot" "$OUT/libproot.so"
install -m 0755 "$PROOT_SRC/src/loader/loader" "$OUT/libproot-loader.so"
"$TOOLCHAIN/llvm-strip" "$OUT/libproot.so" "$OUT/libproot-loader.so"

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
