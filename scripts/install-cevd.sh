#!/usr/bin/env bash
# CeV daemon installer for Arch Linux.
#
# Designed for a brand-new minimal Arch install (base + a compositor):
#   - installs runtime dependencies with pacman
#   - installs /dev/uinput modules-load + udev rules
#   - adds the user to the input group
#   - downloads the prebuilt cevd binary from the latest GitHub release
#     (or builds it from source with --build)
#   - opens firewalld / ufw ports when a firewall is active
#   - installs and enables the systemd user service (cevd.service)
#   - opens a pairing window (QR + 6-digit PIN) when run inside the session
#
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/FeV-06/CeV/main/scripts/install-cevd.sh | bash
#   ./scripts/install-cevd.sh [--version v0.3.0] [--build] [--no-pair] [--skip-deps]
#
# Run as your normal user (not root); the script calls sudo where needed.

set -euo pipefail

REPO="FeV-06/CeV"
INSTALL_PATH="${CEV_INSTALL_PATH:-/usr/local/bin/cevd}"
UDEV_RULE="/etc/udev/rules.d/70-cev-uinput.rules"
MODULES_CONF="/etc/modules-load.d/cev-uinput.conf"
PORT=49152
DISCOVERY_PORT=49153

RELEASE_TAG=""
BUILD_FROM_SOURCE=0
NO_PAIR=0
SKIP_DEPS=0

if [[ -t 1 ]]; then
  BOLD=$'\033[1m'; DIM=$'\033[2m'; RED=$'\033[31m'; GREEN=$'\033[32m'
  YELLOW=$'\033[33m'; RESET=$'\033[0m'
else
  BOLD=""; DIM=""; RED=""; GREEN=""; YELLOW=""; RESET=""
fi

# All logging goes to stderr so helper functions can return values on stdout.
info() { printf '%s==>%s %s\n' "$BOLD" "$RESET" "$*" >&2; }
ok()   { printf '%s[OK]%s %s\n' "$GREEN" "$RESET" "$*" >&2; }
warn() { printf '%s[WARN]%s %s\n' "$YELLOW" "$RESET" "$*" >&2; }
die()  { printf '%s[ERR]%s %s\n' "$RED" "$RESET" "$*" >&2; exit 1; }

usage() {
  cat <<'EOF'
CeV daemon installer for Arch Linux

Options:
  --version <tag>   Install a specific release tag (default: latest, e.g. v0.3.0)
  --build           Build cevd from source instead of downloading the release binary
  --no-pair         Do not open a pairing QR/PIN window at the end
  --skip-deps       Skip pacman dependency installation
  -h, --help        Show this help

Environment:
  CEV_REPO          Override the GitHub repo (default: FeV-06/CeV)
  CEV_INSTALL_PATH  Install cevd to a different path (default: /usr/local/bin/cevd)
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --version)    [[ $# -ge 2 ]] || die "--version needs a tag"; RELEASE_TAG="$2"; shift 2 ;;
    --build)      BUILD_FROM_SOURCE=1; shift ;;
    --no-pair)    NO_PAIR=1; shift ;;
    --skip-deps)  SKIP_DEPS=1; shift ;;
    -h|--help)    usage; exit 0 ;;
    *)            die "Unknown option: $1 (try --help)" ;;
  esac
done

REPO="${CEV_REPO:-$REPO}"
TMP_DIR="$(mktemp -d)"
cleanup() { rm -rf "$TMP_DIR"; }
trap cleanup EXIT

# ---------------------------------------------------------------------------
# Preflight
# ---------------------------------------------------------------------------
if [[ -r /etc/os-release ]]; then
  # shellcheck disable=SC1091
  . /etc/os-release
  [[ "${ID:-}" == "arch" ]] || die "This installer targets Arch Linux (found ID=${ID:-unknown})."
else
  die "/etc/os-release not found; cannot verify this is Arch Linux."
fi

if [[ "${EUID}" -eq 0 ]]; then
  if [[ -n "${SUDO_USER:-}" && "${SUDO_USER}" != "root" ]]; then
    TARGET_USER="$SUDO_USER"
  else
    die "Run this script as your normal user, not as root. It calls sudo where needed."
  fi
else
  TARGET_USER="$(id -un)"
fi

if ! id "$TARGET_USER" >/dev/null 2>&1; then
  die "Target user '$TARGET_USER' does not exist."
fi

command -v pacman >/dev/null 2>&1 || die "pacman not found; this is not a working Arch install."
command -v curl >/dev/null 2>&1 || die "curl not found. Install it first: sudo pacman -S --needed curl"

if [[ "${EUID}" -eq 0 ]]; then
  SUDO=()
else
  command -v sudo >/dev/null 2>&1 || die "sudo not found. Install it or run as root with SUDO_USER set."
  SUDO=(sudo)
fi

ARCH="$(uname -m)"
info "CeV daemon installer — Arch Linux (${ARCH}), user: ${TARGET_USER}"

# ---------------------------------------------------------------------------
# 1. Runtime dependencies
# ---------------------------------------------------------------------------
REQUIRED_PKGS=(wl-clipboard wireplumber playerctl libpulse)
EXTRA_PKGS=(wtype grim android-tools)

if [[ "${SKIP_DEPS}" -eq 0 ]]; then
  info "Installing dependencies: ${REQUIRED_PKGS[*]} ${EXTRA_PKGS[*]}"
  if ! "${SUDO[@]}" pacman -S --needed --noconfirm "${REQUIRED_PKGS[@]}" "${EXTRA_PKGS[@]}"; then
    die "pacman failed. Refresh your system first (sudo pacman -Syu), then re-run this script."
  fi
  ok "Dependencies installed"
else
  info "Skipping dependency installation (--skip-deps)"
fi

# ---------------------------------------------------------------------------
# 2. /dev/uinput access (modules-load + udev rule) and input group
# ---------------------------------------------------------------------------
info "Configuring /dev/uinput access"
printf 'uinput\n' > "$TMP_DIR/cev-uinput.conf"
cat > "$TMP_DIR/70-cev-uinput.rules" <<'EOF'
KERNEL=="uinput", SUBSYSTEM=="misc", TAG+="uaccess", GROUP="input", MODE="0660", OPTIONS+="static_node=uinput"
EOF
"${SUDO[@]}" install -Dm644 "$TMP_DIR/cev-uinput.conf" "$MODULES_CONF"
"${SUDO[@]}" install -Dm644 "$TMP_DIR/70-cev-uinput.rules" "$UDEV_RULE"
"${SUDO[@]}" modprobe uinput 2>/dev/null || warn "modprobe uinput failed (will load on next boot)"
"${SUDO[@]}" udevadm control --reload-rules >/dev/null 2>&1 || true
"${SUDO[@]}" udevadm trigger /dev/uinput >/dev/null 2>&1 \
  || "${SUDO[@]}" udevadm trigger --subsystem-match=misc --sysname-match=uinput >/dev/null 2>&1 \
  || true
ok "Installed $UDEV_RULE and $MODULES_CONF"

NEED_RELOGIN=0
if id -nG "$TARGET_USER" | tr ' ' '\n' | grep -qx input; then
  ok "User '$TARGET_USER' is already in the input group"
else
  info "Adding '$TARGET_USER' to the input group"
  "${SUDO[@]}" usermod -aG input "$TARGET_USER"
  NEED_RELOGIN=1
  ok "Added '$TARGET_USER' to input (takes effect after next login)"
fi

# ---------------------------------------------------------------------------
# 3. Obtain cevd (release binary, or build from source)
# ---------------------------------------------------------------------------
download_release() {
  local tag="$1"
  local url tmp_bin

  if [[ -z "$tag" ]]; then
    tag="$(curl -fsSL "https://api.github.com/repos/${REPO}/releases/latest" \
      | sed -n 's/.*"tag_name"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n1)"
    [[ -n "$tag" ]] || return 1
  fi

  url="https://github.com/${REPO}/releases/download/${tag}/cevd"
  tmp_bin="$TMP_DIR/cevd"
  info "Downloading cevd ${tag} from ${url}"
  curl -fsSL --retry 3 --retry-delay 2 -o "$tmp_bin" "$url" || return 1

  if [[ ! -s "$tmp_bin" ]]; then
    warn "Downloaded cevd is empty"
    return 1
  fi
  if [[ "$(head -c 4 "$tmp_bin" | tr -d '\0')" != $'\x7fELF' ]]; then
    warn "Downloaded file is not an ELF binary"
    return 1
  fi
  chmod +x "$tmp_bin"
  if ! "$tmp_bin" --version >/dev/null 2>&1; then
    warn "Downloaded cevd binary does not run on this machine"
    return 1
  fi
  printf '%s\n' "$tmp_bin"
  return 0
}

build_from_source() {
  info "Building cevd from source"
  if ! command -v cargo >/dev/null 2>&1; then
    info "Installing build dependencies (base-devel, git, rustup)"
    "${SUDO[@]}" pacman -S --needed --noconfirm base-devel git rustup
    rustup default stable
  fi
  command -v git >/dev/null 2>&1 || "${SUDO[@]}" pacman -S --needed --noconfirm git
  local src="$TMP_DIR/CeV"
  git clone --depth 1 "https://github.com/${REPO}.git" "$src"
  (cd "$src" && cargo build --release -p cevd)
  [[ -x "$src/target/release/cevd" ]] || die "Build finished but cevd binary not found"
  printf '%s\n' "$src/target/release/cevd"
  return 0
}

BIN_SRC=""
if [[ "${BUILD_FROM_SOURCE}" -eq 1 ]]; then
  BIN_SRC="$(build_from_source)" || die "Building cevd from source failed"
else
  if [[ "${ARCH}" != "x86_64" ]]; then
    warn "No prebuilt cevd release for ${ARCH}; falling back to building from source"
    BIN_SRC="$(build_from_source)" || die "Building cevd from source failed"
  else
    BIN_SRC="$(download_release "${RELEASE_TAG}")" || {
      warn "Could not download a prebuilt cevd; falling back to building from source"
      BIN_SRC="$(build_from_source)" || die "Could not download or build cevd"
    }
  fi
fi

info "Installing cevd to ${INSTALL_PATH}"
"${SUDO[@]}" install -Dm755 "$BIN_SRC" "$INSTALL_PATH"
CEV_BIN="$INSTALL_PATH"
"$CEV_BIN" --version >/dev/null 2>&1 || die "Installed cevd failed to run: $CEV_BIN --version"
ok "Installed $($CEV_BIN --version 2>/dev/null || echo cevd)"

# ---------------------------------------------------------------------------
# 4. Firewall (only when one is active)
# ---------------------------------------------------------------------------
if command -v firewall-cmd >/dev/null 2>&1 && "${SUDO[@]}" firewall-cmd --state >/dev/null 2>&1; then
  info "Opening firewalld ports (${PORT}/tcp, ${PORT}/udp, ${DISCOVERY_PORT}/udp)"
  "${SUDO[@]}" firewall-cmd \
    --add-port="${PORT}/tcp" \
    --add-port="${PORT}/udp" \
    --add-port="${DISCOVERY_PORT}/udp" --permanent >/dev/null
  "${SUDO[@]}" firewall-cmd --reload >/dev/null
  ok "firewalld ports open"
elif command -v ufw >/dev/null 2>&1 && "${SUDO[@]}" ufw status 2>/dev/null | grep -qi "Status: active"; then
  info "Opening ufw ports (${PORT}/tcp, ${PORT}/udp, ${DISCOVERY_PORT}/udp)"
  "${SUDO[@]}" ufw allow "${PORT}/tcp" >/dev/null
  "${SUDO[@]}" ufw allow "${PORT}/udp" >/dev/null
  "${SUDO[@]}" ufw allow "${DISCOVERY_PORT}/udp" >/dev/null
  ok "ufw ports open"
else
  info "No active firewalld/ufw detected; skipping firewall setup"
fi

# ---------------------------------------------------------------------------
# 5. systemd user service
# ---------------------------------------------------------------------------
IN_SESSION=0
if [[ -n "${WAYLAND_DISPLAY:-}" || -n "${NIRI_SOCKET:-}" || -n "${HYPRLAND_INSTANCE_SIGNATURE:-}" ]]; then
  IN_SESSION=1
fi

UINPUT_RW=0
if [[ -r /dev/uinput && -w /dev/uinput ]]; then
  UINPUT_RW=1
fi

if [[ "${IN_SESSION}" -eq 1 && "${UINPUT_RW}" -eq 1 ]]; then
  info "Running cevd setup (writes unit, enables cevd.service, imports session env)"
  "$CEV_BIN" setup -y --no-pair || warn "cevd setup returned non-zero; run 'cevd setup' manually inside your session"
else
  if [[ "${IN_SESSION}" -eq 0 ]]; then
    warn "Not inside a Wayland session (WAYLAND_DISPLAY/NIRI_SOCKET unset); installing the service without starting it"
  fi
  if [[ "${UINPUT_RW}" -eq 0 ]]; then
    warn "/dev/uinput is not writable by '$TARGET_USER' yet; log out and back in (input group), then run: cevd setup -y"
  fi
  "$CEV_BIN" install-service --no-start || warn "Could not write the systemd user unit"
fi

# ---------------------------------------------------------------------------
# 6. Pairing
# ---------------------------------------------------------------------------
if [[ "${IN_SESSION}" -eq 1 && "${UINPUT_RW}" -eq 1 && "${NO_PAIR}" -eq 0 ]]; then
  info "Opening a pairing window (QR + 6-digit PIN)"
  "$CEV_BIN" pair || warn "Could not open a pairing window; run 'cevd pair' inside your session"
fi

# ---------------------------------------------------------------------------
# Summary
# ---------------------------------------------------------------------------
echo
ok "CeV daemon installed at ${CEV_BIN}"
"$CEV_BIN" status || true
echo
if [[ "${IN_SESSION}" -eq 0 ]]; then
  echo "Next steps:"
  echo "  1. Log into your Wayland session (niri / Hyprland)."
  echo "  2. Run: cevd setup -y     (enables cevd.service and prints the pairing QR/PIN)"
  echo "  3. Install the CeV Android app from https://github.com/${REPO}/releases"
elif [[ "${NO_PAIR}" -eq 1 ]]; then
  echo "Next steps:"
  echo "  - Run 'cevd pair' to print the pairing QR/PIN."
  echo "  - Install the CeV Android app from https://github.com/${REPO}/releases"
else
  echo "Scan the QR code above with the CeV Android app, or enter the 6-digit PIN."
  echo "Android app: https://github.com/${REPO}/releases"
fi
if [[ "${NEED_RELOGIN}" -eq 1 ]]; then
  echo
  echo "Note: '$TARGET_USER' was added to the input group. Log out and back in for full /dev/input access."
fi
