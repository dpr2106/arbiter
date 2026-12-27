#!/usr/bin/env sh
set -eu

REPO="dpr2106/arbiter"
INSTALL_DIR="${ARBITER_INSTALL_DIR:-$HOME/.local/share/arbiter}"
BIN_DIR="${ARBITER_BIN_DIR:-$HOME/.local/bin}"

OS="$(uname -s)"
ARCH="$(uname -m)"

case "$OS:$ARCH" in
  Linux:x86_64|Linux:amd64) ASSET="arbiter-Linux-X64.tar.gz" ;;
  Darwin:arm64|Darwin:aarch64) ASSET="arbiter-macOS-ARM64.tar.gz" ;;
  Darwin:x86_64) ASSET="arbiter-macOS-X64.tar.gz" ;;
  *)
    echo "Unsupported platform: $OS ($ARCH). Build from source with ./mvnw package -DskipTests" >&2
    exit 1
    ;;
esac

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

BASE_URL="https://github.com/$REPO/releases/latest/download"
echo "Downloading $ASSET (zero external Java dependency)..."
curl -fsSL "$BASE_URL/$ASSET" -o "$TMP_DIR/$ASSET"
curl -fsSL "$BASE_URL/checksums.txt" -o "$TMP_DIR/checksums.txt"

if command -v sha256sum >/dev/null 2>&1; then
  (cd "$TMP_DIR" && grep " $ASSET\$" checksums.txt | sha256sum -c -)
elif command -v shasum >/dev/null 2>&1; then
  (cd "$TMP_DIR" && grep " $ASSET\$" checksums.txt | shasum -a 256 -c -)
fi

rm -rf "$INSTALL_DIR"
mkdir -p "$INSTALL_DIR" "$BIN_DIR"
tar -xzf "$TMP_DIR/$ASSET" -C "$INSTALL_DIR"
chmod +x "$INSTALL_DIR/scripts/arbiter"
ln -sf "$INSTALL_DIR/scripts/arbiter" "$BIN_DIR/arbiter"

echo "Installed Arbiter to $INSTALL_DIR"
"$BIN_DIR/arbiter" --version
case ":$PATH:" in
  *":$BIN_DIR:"*) ;;
  *) echo "Add $BIN_DIR to your PATH: export PATH=\"$BIN_DIR:\$PATH\"" ;;
esac
