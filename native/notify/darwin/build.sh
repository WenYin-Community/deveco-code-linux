#!/usr/bin/env bash
# Builds the in-process macOS notification shim into native/notify/prebuilt, which
# both packaging pipelines read (IntelliJ plugin resources, CLI vendor dir).
# Requires the Xcode command line tools (clang).
set -euo pipefail

cd "$(dirname "$0")"

OUT_DIR="../prebuilt/darwin"
OUT="$OUT_DIR/libnotify_shim.dylib"

# Lowest macOS the shim supports. The backend uses the legacy
# NSUserNotification API (available since 10.8) and Foundation only; pinning
# also stops clang from stamping the build host's version.
MIN_OS="11.0"

SYMBOLS=(
  DevNotifyInit
  DevNotifyShow
  DevNotifyClose
  DevNotifyRemoveAll
  DevNotifyShutdown
  DevNotifyAuthorizationStatus
  DevNotifySetCallback
  DevNotifyLastError
  DevNotifyApiVersion
  DevNotifyPoll
  DevNotifyAlertSetting
  DevNotifySettingsSnapshot
)

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

clang -dynamiclib -fobjc-arc -O2 -Wall \
  -arch arm64 -arch x86_64 \
  -mmacosx-version-min="$MIN_OS" \
  -fvisibility=hidden \
  -framework Foundation \
  -install_name "@rpath/libnotify_shim.dylib" \
  -o "$TMP/libnotify_shim.dylib" \
  notify_shim.m

# The IDE loads plugin natives from an app bundle; ad-hoc signing keeps Gatekeeper
# from rejecting the dylib without requiring a developer certificate.
codesign --force --sign - "$TMP/libnotify_shim.dylib"

# The plugin binds these by name through JNA; a rename or a hidden export turns
# every notification into a silent fallback.
for symbol in "${SYMBOLS[@]}"; do
  nm -gU "$TMP/libnotify_shim.dylib" | grep -q "_${symbol}\$" || {
    echo "missing exported symbol: $symbol" >&2
    exit 1
  }
done

# Both slices must declare the same floor, otherwise one architecture refuses to
# load on the oldest supported macOS.
for arch in arm64 x86_64; do
  minos="$(otool -arch "$arch" -l "$TMP/libnotify_shim.dylib" |
    awk '/LC_BUILD_VERSION/{found=1} found && /minos/{print $2; exit}')"
  if [[ "$minos" != "$MIN_OS" ]]; then
    echo "unexpected minos for $arch: '$minos' (want $MIN_OS)" >&2
    exit 1
  fi
done

mkdir -p "$OUT_DIR"
mv "$TMP/libnotify_shim.dylib" "$OUT"

echo "built $OUT (min macos $MIN_OS)"
lipo -info "$OUT"

# Refresh the darwin line of prebuilt/SHA256SUMS. The win32 line is owned by
# win32/build.cmd and must survive; both packaging pipelines verify this file,
# so a stale artifact now fails the build instead of shipping.
SUMS="../prebuilt/SHA256SUMS"
SUMS_TMP="$TMP/SHA256SUMS"
hash="$(shasum -a 256 "$OUT" | awk '{print $1}')"
grep -v 'darwin/libnotify_shim.dylib' "$SUMS" > "$SUMS_TMP" || true
printf '%s  darwin/libnotify_shim.dylib\n' "$hash" >> "$SUMS_TMP"
mv "$SUMS_TMP" "$SUMS"
echo "updated $SUMS"
