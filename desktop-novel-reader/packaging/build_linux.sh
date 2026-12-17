#!/usr/bin/env bash
# Build the Linux x64 package inside quay.io/pypa/manylinux_2_28_x86_64 (glibc 2.28),
# so the result runs on 统信 UOS 20+ / Deepin 20+ / Debian 10+ / Ubuntu 20.04+ and newer.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$PROJECT_DIR"

# Install Qt 6 xcb runtime dependencies so PyInstaller bundles them into _internal/
# (统信 UOS / Deepin / minimal Ubuntu often do not preinstall libxcb-cursor0).
dnf install -y epel-release || true
dnf install -y \
  libxkbcommon libxkbcommon-x11 libxcb libX11 libSM libICE \
  xcb-util xcb-util-cursor xcb-util-wm xcb-util-image xcb-util-keysyms xcb-util-renderutil \
  fontconfig freetype dbus-libs glib2 mesa-libEGL mesa-libGL binutils findutils

if ! command -v uv >/dev/null 2>&1; then
  curl -LsSf https://astral.sh/uv/install.sh | sh
  export PATH="$HOME/.local/bin:$PATH"
fi

# Force uv's managed shared-library CPython 3.12 (manylinux's /opt/python is static and lacks libpython3.12.so)
rm -rf .venv build dist
uv python install 3.12
uv sync --python 3.12 --managed-python --frozen
.venv/bin/pyinstaller --noconfirm --clean packaging/novel_reader.spec

# Ensure critical xcb/xkb helper shared libraries are present in _internal/
for lib_pattern in \
  libxcb-cursor.so.0 \
  libxcb-xinerama.so.0 \
  libxcb-icccm.so.4 \
  libxcb-image.so.0 \
  libxcb-keysyms.so.1 \
  libxcb-render-util.so.0 \
  libxcb-util.so.1 \
  libxkbcommon-x11.so.0 \
  libxkbcommon.so.0; do
  if [ ! -e "dist/NovelReader/_internal/${lib_pattern}" ]; then
    for sysdir in /usr/lib64 /lib64; do
      if [ -e "${sysdir}/${lib_pattern}" ]; then
        cp -L "${sysdir}/${lib_pattern}" "dist/NovelReader/_internal/${lib_pattern}"
        echo "Explicitly bundled ${sysdir}/${lib_pattern}"
        break
      fi
    done
  fi
done

test -f dist/NovelReader/_internal/libxcb-cursor.so.0 || {
  echo "ERROR: libxcb-cursor.so.0 was not bundled" >&2
  exit 1
}

cp packaging/linux/run.sh dist/NovelReader/run.sh
cp packaging/linux/README-Linux.txt dist/NovelReader/README-Linux.txt
chmod +x dist/NovelReader/NovelReader dist/NovelReader/run.sh

echo "Diagnostic: highest non-weak GLIBC symbol across bundled binaries:"
find dist/NovelReader -type f \( -name 'NovelReader' -o -name '*.so*' \) -print0 \
  | xargs -0 objdump -T 2>/dev/null \
  | awk '!/[[:space:]]w[[:space:]]/ && /GLIBC_/ { match($0, /GLIBC_[0-9.]+/); print substr($0, RSTART+6, RLENGTH-6) }' \
  | sort -uV | tail -n 5 || true

tar -czf dist/NovelReader-linux-x64.tar.gz -C dist NovelReader
ls -lh dist/NovelReader-linux-x64.tar.gz

rm -rf build .venv
if [ -n "${HOST_UID:-}" ] && [ -n "${HOST_GID:-}" ]; then
  chown -R "${HOST_UID}:${HOST_GID}" dist || true
fi
