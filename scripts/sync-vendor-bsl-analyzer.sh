#!/usr/bin/env bash
# Sync bsl-analyzer workspace into MetaVision vendor/
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TARGET="${SCRIPT_DIR}/../vendor/bsl-analyzer"
SOURCE="${1:-../bsl-analyzer}"

if [[ ! -d "$SOURCE" ]]; then
  echo "Source not found: $SOURCE" >&2
  exit 1
fi

SOURCE="$(cd "$SOURCE" && pwd)"
mkdir -p "$TARGET"

echo "Syncing bsl-analyzer"
echo "  from: $SOURCE"
echo "  to:   $TARGET"

rsync -a --delete \
  --exclude target \
  --exclude .git \
  --exclude .idea \
  --exclude .vscode \
  --exclude node_modules \
  "$SOURCE/" "$TARGET/"

PKG_VERSION="$(grep -m1 'version = ' "$SOURCE/Cargo.toml" | sed 's/.*"\(.*\)".*/\1/')"
STAMP="$(date -Iseconds)"
PATCH_NOTE="rusqlite 0.40->0.39 (cfg_select stable toolchain compatibility)"
cat > "$TARGET/VENDOR_VERSION" <<EOF
version=$PKG_VERSION
source=$SOURCE
synced_at=$STAMP
patches=$PATCH_NOTE
EOF

# MetaVision patch: rusqlite 0.40 uses unstable cfg_select! on stable Rust.
if [[ -f "$TARGET/Cargo.toml" ]]; then
  if grep -q 'rusqlite = { version = "0.40"' "$TARGET/Cargo.toml"; then
    sed -i 's/rusqlite = { version = "0.40"/rusqlite = { version = "0.39"/' "$TARGET/Cargo.toml"
    echo "Applied MetaVision patch: rusqlite 0.40 -> 0.39"
  fi
fi

echo "Done. Vendor version: $PKG_VERSION"
