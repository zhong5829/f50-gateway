#!/bin/sh
# Build the OpenWrt apk v3 package (f50-gateway) with apk-tools v3 `apk mkpkg`.
# Runs inside an Alpine edge container (apk-tools >= 3) or an OpenWrt 25.12 SDK.
#
#   docker run --rm -v "$PWD":/work -w /work alpine:edge \
#       sh -c "apk add --no-cache apk-tools && sh f50-gateway/build-apk.sh"
#
# Output (default): f50-gateway/out/f50-gateway-0.1.0-r1.apk
# Also emitted for review: f50-gateway.control (metadata) and
# f50-gateway-<ver>-data.tar.gz (staged file tree).
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PKG_NAME=f50-gateway
PKG_VER=${PKG_VER:-0.1.0-r1}
PKG_ARCH=${PKG_ARCH:-aarch64_generic}
PKG_MAINTAINER=${PKG_MAINTAINER:-f50-remote maintainers}
PKG_DESC="REST+WebSocket gateway (SMS/calls/Bluetooth/status) for MU300 F50"
PKG_URL=${PKG_URL:-https://github.com/zhong5829/f50-gateway}
OUT_DIR=${OUT_DIR:-"$SCRIPT_DIR/out"}
mkdir -p "$OUT_DIR"

echo "[1/5] Staging package filesystem..."
STAGE=$(mktemp -d "${TMPDIR:-/tmp}/f50-gateway-stage.XXXXXX")
trap 'rm -rf "$STAGE"' EXIT
mkdir -p "$STAGE/root"
cp -a "$SCRIPT_DIR/files/." "$STAGE/root/"
rm -rf "$STAGE/root/opt/f50-gateway/__pycache__"
chmod 0755 "$STAGE/root/opt/f50-gateway/gateway.py"
chmod 0755 "$STAGE/root/etc/init.d/f50-gateway"
chmod 0755 "$STAGE/root/etc/uci-defaults/95-f50-gateway"
chmod 0644 "$STAGE/root/etc/config/f50-gateway"

echo "[2/5] Writing package scripts..."
cat > "$STAGE/post-install" <<'EOF'
#!/bin/sh
# After install/upgrade: enable and (re)start the service.
# /opt/f50-gateway/data is created by the service and survives upgrades.
/etc/init.d/f50-gateway enable >/dev/null 2>&1 || true
/etc/init.d/f50-gateway restart >/dev/null 2>&1 || true
exit 0
EOF
cat > "$STAGE/pre-deinstall" <<'EOF'
#!/bin/sh
# Before removal: stop and disable the service. Package files are deleted by
# apk itself; /opt/f50-gateway/data is preserved on purpose.
/etc/init.d/f50-gateway stop >/dev/null 2>&1 || true
/etc/init.d/f50-gateway disable >/dev/null 2>&1 || true
rm -f /opt/f50-gateway/gateway.py 2>/dev/null || true
rmdir /opt/f50-gateway 2>/dev/null || true
exit 0
EOF
chmod 0755 "$STAGE/post-install" "$STAGE/pre-deinstall"

echo "[3/5] Generating control and data.tar.gz for review..."
{
	echo "pkgname: $PKG_NAME"
	echo "pkgver: $PKG_VER"
	echo "arch: $PKG_ARCH"
	echo "depends: python3-light python3-urllib"
	echo "maintainer: $PKG_MAINTAINER"
	echo "pkgdesc: $PKG_DESC"
	echo "url: $PKG_URL"
	echo "license: MIT"
} > "$OUT_DIR/$PKG_NAME.control"
tar -czf "$OUT_DIR/$PKG_NAME-$PKG_VER-data.tar.gz" -C "$STAGE/root" .

echo "[4/5] Packaging APKv3 ($PKG_NAME-$PKG_VER, $PKG_ARCH)..."
APK_CMD=${APK_BIN:-apk}
if ! command -v "$APK_CMD" >/dev/null 2>&1; then
	echo "ERROR: apk not found. Run inside an Alpine edge container (apk-tools v3)." >&2
	exit 1
fi
if ! "$APK_CMD" mkpkg --help 2>&1 | grep -q -- '--files'; then
	echo "ERROR: apk mkpkg has no --files support (apk-tools v3 required)." >&2
	exit 1
fi
APK_OUT="$OUT_DIR/$PKG_NAME-$PKG_VER.apk"
"$APK_CMD" mkpkg \
	--files "$STAGE/root" \
	--output "$APK_OUT" \
	--info "name:$PKG_NAME" \
	--info "version:$PKG_VER" \
	--info "arch:$PKG_ARCH" \
	--info "depends:python3-light python3-urllib" \
	--info "maintainer:$PKG_MAINTAINER" \
	--info "description:$PKG_DESC" \
	--info "license:MIT" \
	--info "url:$PKG_URL" \
	--script "post-install:$STAGE/post-install" \
	--script "post-upgrade:$STAGE/post-install" \
	--script "pre-deinstall:$STAGE/pre-deinstall"

echo "[5/5] Done."
( cd "$OUT_DIR" && sha256sum "$PKG_NAME-$PKG_VER.apk" > SHA256SUMS )
echo "Built: $APK_OUT"
