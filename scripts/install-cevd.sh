#!/usr/bin/env bash
# CeV daemon one-click installer for Arch Linux (Hyprland & Niri).
#
# Designed for a clean, fresh minimal Arch install with a pure-bash dynamic TUI
# (zero external dependencies beyond bash).
#
# Security model for privileged (sudo) steps:
#   - Manual mode (default interactive option): prints exact copy-paste sudo
#     commands for you to review and run yourself in another terminal, then
#     verifies the result before continuing.
#   - Guided sudo mode: grant sudo mid-way (via standard `sudo -v`) so the
#     script runs each displayed command directly.
#   You can switch from Manual to Guided sudo at any prompt.
#
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/FeV-06/CeV/main/scripts/install-cevd.sh | bash
#   ./scripts/install-cevd.sh [options]
#
# Options:
#   --version <tag>       Install a specific release tag (default: latest)
#   --build               Build cevd from source instead of downloading release
#   --compositor <name>   niri | hyprland | both | none
#   --sudo-mode <mode>    ask | manual | auto (default: ask in TUI, auto in --yes)
#   --user-install        Install cevd to ~/.local/bin/cevd (no sudo needed for binary)
#   --no-pair             Do not open a pairing QR/PIN window at the end
#   --skip-deps           Skip pacman dependency installation
#   --skip-ffmpeg         Skip optional ffmpeg install (used for hardware video stream)
#   -y, --yes             Non-interactive mode (no TUI prompts)
#   -h, --help            Show this help
#
# Environment:
#   CEV_REPO              Override the GitHub repo (default: FeV-06/CeV)
#   CEV_INSTALL_PATH      Override install path (default: /usr/local/bin/cevd)

set -euo pipefail

REPO="${CEV_REPO:-FeV-06/CeV}"
INSTALL_PATH="${CEV_INSTALL_PATH:-/usr/local/bin/cevd}"
UDEV_RULE="/etc/udev/rules.d/70-cev-uinput.rules"
MODULES_CONF="/etc/modules-load.d/cev-uinput.conf"
PORT=49152
DISCOVERY_PORT=49153

RELEASE_TAG=""
BUILD_FROM_SOURCE=0
COMPOSITOR=""
SUDO_MODE="ask"
USER_INSTALL=0
NO_PAIR=0
SKIP_DEPS=0
SKIP_FFMPEG=0
NON_INTERACTIVE=0

# ---------------------------------------------------------------------------
# Colors & TUI detection
# ---------------------------------------------------------------------------
TTY_IN=""
HAS_TTY=0
if [[ -t 1 ]] && [[ -r /dev/tty && -w /dev/tty ]]; then
  HAS_TTY=1
  TTY_IN="/dev/tty"
fi

if [[ -t 1 || "${HAS_TTY}" -eq 1 ]]; then
  BOLD=$'\033[1m'; DIM=$'\033[2m'; RED=$'\033[31m'; GREEN=$'\033[32m'
  YELLOW=$'\033[33m'; CYAN=$'\033[36m'; MAGENTA=$'\033[35m'; RESET=$'\033[0m'
else
  BOLD=""; DIM=""; RED=""; GREEN=""; YELLOW=""; CYAN=""; MAGENTA=""; RESET=""
fi

# All logging goes to stderr so helper functions can return values on stdout.
info() { printf '%s==>%s %s\n' "$CYAN$BOLD" "$RESET" "$*" >&2; }
ok()   { printf '%s[OK]%s %s\n' "$GREEN" "$RESET" "$*" >&2; }
warn() { printf '%s[WARN]%s %s\n' "$YELLOW" "$RESET" "$*" >&2; }
die()  { printf '%s[ERR]%s %s\n' "$RED" "$RESET" "$*" >&2; exit 1; }

usage() {
  sed -n '2,34p' "${BASH_SOURCE[0]:-$0}" 2>/dev/null | sed 's/^# \{0,1\}//' || true
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --version)     [[ $# -ge 2 ]] || die "--version needs a tag"; RELEASE_TAG="$2"; shift 2 ;;
    --build)       BUILD_FROM_SOURCE=1; shift ;;
    --compositor)  [[ $# -ge 2 ]] || die "--compositor needs niri|hyprland|both|none"; COMPOSITOR="$2"; shift 2 ;;
    --sudo-mode)   [[ $# -ge 2 ]] || die "--sudo-mode needs ask|manual|auto"; SUDO_MODE="$2"; shift 2 ;;
    --user-install) USER_INSTALL=1; shift ;;
    --no-pair)     NO_PAIR=1; shift ;;
    --skip-deps)   SKIP_DEPS=1; shift ;;
    --skip-ffmpeg) SKIP_FFMPEG=1; shift ;;
    -y|--yes)      NON_INTERACTIVE=1; shift ;;
    -h|--help)     usage; exit 0 ;;
    *)             die "Unknown option: $1 (try --help)" ;;
  esac
done

case "$SUDO_MODE" in
  ask|manual|auto) ;;
  *) die "Invalid --sudo-mode: $SUDO_MODE (expected ask|manual|auto)" ;;
esac

if [[ -n "$COMPOSITOR" ]]; then
  case "$COMPOSITOR" in
    niri|hyprland|both|none) ;;
    *) die "Invalid --compositor: $COMPOSITOR (expected niri|hyprland|both|none)" ;;
  esac
fi

if [[ "$NON_INTERACTIVE" -eq 1 || "$HAS_TTY" -eq 0 ]]; then
  NON_INTERACTIVE=1
  if [[ "$SUDO_MODE" == "ask" ]]; then
    SUDO_MODE="auto"
  fi
fi

if [[ "$USER_INSTALL" -eq 1 && -z "${CEV_INSTALL_PATH:-}" ]]; then
  INSTALL_PATH="${HOME}/.local/bin/cevd"
fi

TMP_DIR="$(mktemp -d)"
cleanup() { rm -rf "$TMP_DIR"; }
trap cleanup EXIT

# ---------------------------------------------------------------------------
# TUI step tracker & helpers
# ---------------------------------------------------------------------------
STEP_NAMES=(
  "Preflight & Arch check"
  "Runtime dependencies"
  "uinput & input group"
  "Install cevd binary"
  "Firewall rules"
  "Systemd service & session"
  "Device pairing"
)
STEP_STATE=("pending" "pending" "pending" "pending" "pending" "pending" "pending")

draw_banner() {
  printf '%s' "$CYAN$BOLD" >&2
  cat >&2 <<'EOF'
  ┌──────────────────────────────────────────────────────────┐
  │   CeV Installer  ·  Arch Linux (Niri & Hyprland)         │
  │   Ultra-low-latency remote trackpad, IME & display deck  │
  └──────────────────────────────────────────────────────────┘
EOF
  printf '%s' "$RESET" >&2
}

draw_status() {
  [[ "$NON_INTERACTIVE" -eq 1 ]] && return 0
  printf '\n%sProgress:%s\n' "$BOLD" "$RESET" >&2
  local i sym col
  for i in "${!STEP_NAMES[@]}"; do
    case "${STEP_STATE[$i]}" in
      done)    sym="✓"; col="$GREEN" ;;
      running) sym=">"; col="$CYAN" ;;
      warn)    sym="!"; col="$YELLOW" ;;
      skip)    sym="-"; col="$DIM" ;;
      fail)    sym="✗"; col="$RED" ;;
      *)       sym=" "; col="$DIM" ;;
    esac
    printf '  %s[%s]%s %s\n' "$col" "$sym" "$RESET" "${STEP_NAMES[$i]}" >&2
  done
  printf '\n' >&2
}

set_step() {
  local idx="$1" state="$2"
  STEP_STATE[$idx]="$state"
  if [[ "$NON_INTERACTIVE" -eq 0 && "$state" == "running" ]]; then
    draw_status
  fi
}

read_line() {
  local prompt="$1" out=""
  printf '%s' "$prompt" >&2
  if [[ -n "$TTY_IN" ]]; then
    IFS= read -r out <"$TTY_IN" || out=""
  else
    IFS= read -r out || out=""
  fi
  printf '%s' "$out"
}

# Arrow-key or number-key single-select menu. Prints selected 0-based index on stdout.
tui_select() {
  local title="$1"
  shift
  local options=("$@")
  local count="${#options[@]}"
  local idx=0

  if [[ "$NON_INTERACTIVE" -eq 1 ]]; then
    printf '0\n'
    return 0
  fi

  printf '\n%s%s%s\n' "$BOLD" "$title" "$RESET" >&2
  printf '%s(Use ↑/↓ or 1-%d, Enter to confirm)%s\n' "$DIM" "$count" "$RESET" >&2

  local render_menu
  render_menu() {
    local i
    for i in "${!options[@]}"; do
      if [[ "$i" -eq "$idx" ]]; then
        printf '  %s❯ %d) %s%s\n' "$CYAN$BOLD" "$((i + 1))" "${options[$i]}" "$RESET" >&2
      else
        printf '    %d) %s\n' "$((i + 1))" "${options[$i]}" >&2
      fi
    done
  }

  render_menu
  local key rest
  while true; do
    IFS= read -rsn1 key <"$TTY_IN" || break
    case "$key" in
      "") break ;; # Enter
      $'\x1b')
        IFS= read -rsn2 -t 0.1 rest <"$TTY_IN" || rest=""
        case "$rest" in
          "[A") idx=$(( (idx - 1 + count) % count )) ;;
          "[B") idx=$(( (idx + 1) % count )) ;;
        esac
        ;;
      k|K) idx=$(( (idx - 1 + count) % count )) ;;
      j|J) idx=$(( (idx + 1) % count )) ;;
      [1-9])
        if (( key >= 1 && key <= count )); then
          idx=$((key - 1))
          break
        fi
        ;;
    esac
    printf '\033[%dA\r\033[J' "$count" >&2
    render_menu
  done

  printf '\033[%dA\r\033[J' "$count" >&2
  printf '  %s✓%s %s\n' "$GREEN" "$RESET" "${options[$idx]}" >&2
  printf '%d\n' "$idx"
}

# ---------------------------------------------------------------------------
# Dual-mode sudo helper (Manual copy-paste OR Guided sudo mid-way)
# ---------------------------------------------------------------------------
SUDO_READY=0

ensure_sudo_mode() {
  [[ "${EUID}" -eq 0 ]] && return 0
  if [[ "$SUDO_MODE" == "ask" ]]; then
    local choice
    choice="$(tui_select \
      "How should privileged (sudo) steps be handled?" \
      "Manual mode — show exact sudo commands for me to run myself (recommended)" \
      "Guided sudo — grant sudo mid-way so the script runs each shown command")"
    if [[ "$choice" -eq 0 ]]; then
      SUDO_MODE="manual"
    else
      SUDO_MODE="auto"
    fi
  fi
}

activate_sudo() {
  [[ "${EUID}" -eq 0 ]] && return 0
  command -v sudo >/dev/null 2>&1 || die "sudo not found. Run in manual mode as root in another terminal or install sudo."
  if [[ "$SUDO_READY" -eq 0 ]]; then
    info "Requesting sudo access (password is handled directly by sudo, never stored)"
    sudo -v <"${TTY_IN:-/dev/stdin}" || return 1
    SUDO_READY=1
  fi
  return 0
}

# Runs a privileged step described by:
#   run_priv <label> <command-to-show-and-run> [verify-fn]
# In manual mode, prints the exact command, waits for Enter, and runs verify-fn
# (if provided). Users can also type 's' to switch to guided sudo mid-way or
# 'k' to skip the step.
run_priv() {
  local label="$1"
  local cmd="$2"
  local verify_fn="${3:-}"

  if [[ "${EUID}" -eq 0 ]]; then
    info "${label}"
    bash -c "$cmd"
    return $?
  fi

  ensure_sudo_mode

  while true; do
    if [[ "$SUDO_MODE" == "auto" ]]; then
      if ! activate_sudo; then
        warn "sudo authentication failed; switching to manual mode for this step."
        SUDO_MODE="manual"
        continue
      fi
      info "${label}"
      printf '  %s$ sudo %s%s\n' "$DIM" "$cmd" "$RESET" >&2
      if sudo bash -c "$cmd"; then
        if [[ -n "$verify_fn" ]] && ! "$verify_fn"; then
          warn "Verification did not pass after running command."
          return 1
        fi
        return 0
      else
        warn "Command failed: sudo ${cmd}"
        return 1
      fi
    fi

    # Manual mode
    printf '\n%s┌─ Sudo Required: %s%s\n' "$YELLOW$BOLD" "$label" "$RESET" >&2
    printf '%s│%s Run this command yourself in another terminal:\n' "$YELLOW" "$RESET" >&2
    printf '%s│%s\n' "$YELLOW" "$RESET" >&2
    printf '%s│%s   %ssudo %s%s\n' "$YELLOW" "$RESET" "$BOLD" "$cmd" "$RESET" >&2
    printf '%s│%s\n' "$YELLOW" "$RESET" >&2
    printf '%s└─%s Press %sEnter%s when done, %ss%s to grant sudo mid-way, or %sk%s to skip: ' \
      "$YELLOW" "$RESET" "$BOLD" "$RESET" "$BOLD" "$RESET" "$BOLD" "$RESET" >&2

    local ans=""
    IFS= read -r ans <"${TTY_IN:-/dev/stdin}" || ans=""
    case "${ans,,}" in
      s|sudo)
        SUDO_MODE="auto"
        continue
        ;;
      k|skip)
        warn "Skipped: ${label}"
        return 2
        ;;
      *)
        if [[ -z "$verify_fn" ]]; then
          return 0
        fi
        if "$verify_fn"; then
          ok "Verified: ${label}"
          return 0
        fi
        warn "Could not verify '${label}' yet. Run the command above, type 's' for guided sudo, or 'k' to skip."
        ;;
    esac
  done
}

# ---------------------------------------------------------------------------
# Preflight
# ---------------------------------------------------------------------------
set_step 0 "running"
if [[ "$NON_INTERACTIVE" -eq 0 ]]; then
  draw_banner
fi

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
    die "Run this script as your normal user, not as root."
  fi
else
  TARGET_USER="$(id -un)"
fi

id "$TARGET_USER" >/dev/null 2>&1 || die "Target user '$TARGET_USER' does not exist."
command -v pacman >/dev/null 2>&1 || die "pacman not found; this is not a working Arch install."
command -v curl >/dev/null 2>&1 || die "curl not found. Install it first: sudo pacman -S --needed curl"

ARCH="$(uname -m)"
DETECTED_COMP="none"
if [[ -n "${NIRI_SOCKET:-}" ]] || command -v niri >/dev/null 2>&1; then
  DETECTED_COMP="niri"
fi
if [[ -n "${HYPRLAND_INSTANCE_SIGNATURE:-}" ]] || command -v Hyprland >/dev/null 2>&1 || command -v hyprland >/dev/null 2>&1; then
  if [[ "$DETECTED_COMP" == "niri" ]]; then
    DETECTED_COMP="both"
  else
    DETECTED_COMP="hyprland"
  fi
fi

ok "Arch Linux (${ARCH}), user: ${TARGET_USER}, detected compositor: ${DETECTED_COMP}"
set_step 0 "done"

# ---------------------------------------------------------------------------
# Interactive TUI Configuration Wizard
# ---------------------------------------------------------------------------
if [[ "$NON_INTERACTIVE" -eq 0 ]]; then
  if [[ -z "$COMPOSITOR" ]]; then
    comp_idx="$(tui_select \
      "Select Wayland compositor to set up for CeV:" \
      "Detected (${DETECTED_COMP}) — keep / install matching support" \
      "Niri (install niri if missing + IPC deck)" \
      "Hyprland (install hyprland if missing + Lua/legacy IPC deck)" \
      "Both Niri & Hyprland" \
      "None / already installed (uinput input-only mode)")"
    case "$comp_idx" in
      0) COMPOSITOR="$DETECTED_COMP" ;;
      1) COMPOSITOR="niri" ;;
      2) COMPOSITOR="hyprland" ;;
      3) COMPOSITOR="both" ;;
      4) COMPOSITOR="none" ;;
    esac
  fi

  if [[ "$BUILD_FROM_SOURCE" -eq 0 && -z "$RELEASE_TAG" ]]; then
    src_idx="$(tui_select \
      "How should cevd be installed?" \
      "Prebuilt release binary (fastest, latest GitHub release)" \
      "Build from source (requires rustup/cargo)")"
    [[ "$src_idx" -eq 1 ]] && BUILD_FROM_SOURCE=1
  fi

  if [[ "$USER_INSTALL" -eq 0 && -z "${CEV_INSTALL_PATH:-}" ]]; then
    path_idx="$(tui_select \
      "Where should cevd be installed?" \
      "/usr/local/bin/cevd (system-wide, available to systemd & all shells)" \
      "~/.local/bin/cevd (rootless, user-only)")"
    if [[ "$path_idx" -eq 1 ]]; then
      USER_INSTALL=1
      INSTALL_PATH="${HOME}/.local/bin/cevd"
    fi
  fi

  if [[ "$SKIP_FFMPEG" -eq 0 ]]; then
    ff_idx="$(tui_select \
      "Install ffmpeg for hardware-accelerated Screen streaming (H.264/HEVC NVENC)?" \
      "Yes — include ffmpeg" \
      "No — skip ffmpeg (input + JPEG screen fallback still work)")"
    [[ "$ff_idx" -eq 1 ]] && SKIP_FFMPEG=1
  fi

  ensure_sudo_mode
else
  [[ -z "$COMPOSITOR" ]] && COMPOSITOR="$DETECTED_COMP"
fi

# ---------------------------------------------------------------------------
# 1. Runtime & Compositor Dependencies
# ---------------------------------------------------------------------------
set_step 1 "running"
REQUIRED_PKGS=(wl-clipboard wireplumber playerctl libpulse)
EXTRA_PKGS=(wtype grim android-tools)
COMP_PKGS=()
case "$COMPOSITOR" in
  niri)     COMP_PKGS=(niri) ;;
  hyprland) COMP_PKGS=(hyprland) ;;
  both)     COMP_PKGS=(niri hyprland) ;;
  none)     COMP_PKGS=() ;;
esac
OPT_PKGS=()
[[ "$SKIP_FFMPEG" -eq 0 ]] && OPT_PKGS+=(ffmpeg)

ALL_PKGS=("${REQUIRED_PKGS[@]}" "${EXTRA_PKGS[@]}" "${COMP_PKGS[@]}" "${OPT_PKGS[@]}")

verify_pkgs() {
  local p missing=0
  for p in "${ALL_PKGS[@]}"; do
    pacman -Qi "$p" >/dev/null 2>&1 || { warn "Package not yet installed: $p"; missing=1; }
  done
  [[ "$missing" -eq 0 ]]
}

if [[ "$SKIP_DEPS" -eq 1 ]]; then
  info "Skipping dependency installation (--skip-deps)"
  set_step 1 "skip"
elif verify_pkgs >/dev/null 2>&1; then
  ok "All required packages already installed"
  set_step 1 "done"
else
  rc=0
  run_priv "Install runtime dependencies (${#ALL_PKGS[@]} packages)" \
    "pacman -S --needed --noconfirm ${ALL_PKGS[*]}" \
    verify_pkgs || rc=$?
  case "$rc" in
    0) ok "Dependencies installed"; set_step 1 "done" ;;
    2) set_step 1 "warn" ;;
    *) warn "Some packages may be missing; refresh Arch mirrors (sudo pacman -Syu) if needed."; set_step 1 "warn" ;;
  esac
fi

# ---------------------------------------------------------------------------
# 2. /dev/uinput access & input group
# ---------------------------------------------------------------------------
set_step 2 "running"
printf 'uinput\n' > "$TMP_DIR/cev-uinput.conf"
cat > "$TMP_DIR/70-cev-uinput.rules" <<'EOF'
KERNEL=="uinput", SUBSYSTEM=="misc", TAG+="uaccess", GROUP="input", MODE="0660", OPTIONS+="static_node=uinput"
EOF

verify_uinput_rules() {
  [[ -f "$MODULES_CONF" && -f "$UDEV_RULE" ]]
}

if verify_uinput_rules; then
  ok "uinput rules already present ($UDEV_RULE, $MODULES_CONF)"
else
  rc=0
  run_priv "Configure /dev/uinput module & udev rule" \
    "install -Dm644 '${TMP_DIR}/cev-uinput.conf' '${MODULES_CONF}' && install -Dm644 '${TMP_DIR}/70-cev-uinput.rules' '${UDEV_RULE}' && (modprobe uinput || true) && udevadm control --reload-rules && (udevadm trigger /dev/uinput || udevadm trigger --subsystem-match=misc --sysname-match=uinput || true)" \
    verify_uinput_rules || rc=$?
  if [[ "$rc" -ne 0 ]]; then
    warn "/dev/uinput rule not verified; input injection may require a manual rule + reboot."
  fi
fi

NEED_RELOGIN=0
verify_input_group() {
  id -nG "$TARGET_USER" | tr ' ' '\n' | grep -qx input
}

if verify_input_group; then
  ok "User '$TARGET_USER' is already in the input group"
  set_step 2 "done"
else
  rc=0
  run_priv "Add '$TARGET_USER' to the input group" \
    "usermod -aG input '${TARGET_USER}'" \
    verify_input_group || rc=$?
  if [[ "$rc" -eq 0 ]]; then
    NEED_RELOGIN=1
    ok "Added '$TARGET_USER' to input (takes effect after next login)"
    set_step 2 "done"
  else
    set_step 2 "warn"
  fi
fi

# ---------------------------------------------------------------------------
# 3. Obtain & install cevd
# ---------------------------------------------------------------------------
set_step 3 "running"

download_release() {
  local tag="$1" url tmp_bin
  if [[ -z "$tag" ]]; then
    tag="$(curl -fsSL "https://api.github.com/repos/${REPO}/releases/latest" \
      | sed -n 's/.*"tag_name"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' | head -n1)"
    [[ -n "$tag" ]] || return 1
  fi

  url="https://github.com/${REPO}/releases/download/${tag}/cevd"
  tmp_bin="$TMP_DIR/cevd"
  info "Downloading cevd ${tag} from ${url}"
  curl -fsSL --retry 3 --retry-delay 2 -o "$tmp_bin" "$url" || return 1
  [[ -s "$tmp_bin" ]] || { warn "Downloaded cevd is empty"; return 1; }
  [[ "$(head -c 4 "$tmp_bin" | tr -d '\0')" == $'\x7fELF' ]] || { warn "Downloaded file is not an ELF binary"; return 1; }
  chmod +x "$tmp_bin"
  "$tmp_bin" --version >/dev/null 2>&1 || { warn "Downloaded cevd failed to run on this host"; return 1; }
  printf '%s\n' "$tmp_bin"
}

build_from_source() {
  info "Building cevd from source"
  if ! command -v cargo >/dev/null 2>&1; then
    if pacman -Qi rust >/dev/null 2>&1; then
      warn "Arch 'rust' package detected without cargo; ensure cargo is available."
    else
      local b_pkgs="base-devel git rustup"
      run_priv "Install build dependencies (base-devel, git, rustup)" \
        "pacman -S --needed --noconfirm ${b_pkgs}" \
        "" || return 1
      command -v rustup >/dev/null 2>&1 && rustup default stable
    fi
  fi
  if ! command -v git >/dev/null 2>&1; then
    run_priv "Install git" "pacman -S --needed --noconfirm git" "" || return 1
  fi
  local src="$TMP_DIR/CeV"
  git clone --depth 1 "https://github.com/${REPO}.git" "$src"
  (cd "$src" && cargo build --release -p cevd)
  [[ -x "$src/target/release/cevd" ]] || { warn "Build finished but cevd binary not found"; return 1; }
  printf '%s\n' "$src/target/release/cevd"
}

BIN_SRC=""
if [[ "$BUILD_FROM_SOURCE" -eq 1 ]]; then
  BIN_SRC="$(build_from_source)" || die "Building cevd from source failed"
else
  if [[ "$ARCH" != "x86_64" ]]; then
    warn "No prebuilt cevd release for ${ARCH}; falling back to source build"
    BIN_SRC="$(build_from_source)" || die "Building cevd from source failed"
  else
    BIN_SRC="$(download_release "$RELEASE_TAG")" || {
      warn "Could not download prebuilt cevd; falling back to building from source"
      BIN_SRC="$(build_from_source)" || die "Could not download or build cevd"
    }
  fi
fi

verify_cevd_installed() {
  [[ -x "$INSTALL_PATH" ]] && "$INSTALL_PATH" --version >/dev/null 2>&1
}

if [[ "$USER_INSTALL" -eq 1 || -w "$(dirname "$INSTALL_PATH")" ]]; then
  install -Dm755 "$BIN_SRC" "$INSTALL_PATH"
else
  run_priv "Install cevd binary to ${INSTALL_PATH}" \
    "install -Dm755 '${BIN_SRC}' '${INSTALL_PATH}'" \
    verify_cevd_installed || die "Failed to install cevd to ${INSTALL_PATH}"
fi

verify_cevd_installed || die "Installed cevd failed verification: ${INSTALL_PATH} --version"
ok "Installed $("$INSTALL_PATH" --version 2>/dev/null || echo cevd) at ${INSTALL_PATH}"
set_step 3 "done"

# ---------------------------------------------------------------------------
# 4. Firewall (only when active)
# ---------------------------------------------------------------------------
set_step 4 "running"
if command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
  run_priv "Open firewalld ports (${PORT}/tcp, ${PORT}/udp, ${DISCOVERY_PORT}/udp)" \
    "firewall-cmd --add-port=${PORT}/tcp --add-port=${PORT}/udp --add-port=${DISCOVERY_PORT}/udp --permanent && firewall-cmd --reload" \
    "" && set_step 4 "done" || set_step 4 "warn"
elif command -v ufw >/dev/null 2>&1 && systemctl is-active --quiet ufw 2>/dev/null; then
  run_priv "Open ufw ports (${PORT}/tcp, ${PORT}/udp, ${DISCOVERY_PORT}/udp)" \
    "ufw allow ${PORT}/tcp && ufw allow ${PORT}/udp && ufw allow ${DISCOVERY_PORT}/udp" \
    "" && set_step 4 "done" || set_step 4 "warn"
else
  info "No active firewalld/ufw detected; skipping firewall setup"
  set_step 4 "skip"
fi

# ---------------------------------------------------------------------------
# 5. systemd user service & compositor session check
# ---------------------------------------------------------------------------
set_step 5 "running"
IN_SESSION=0
if [[ -n "${WAYLAND_DISPLAY:-}" || -n "${NIRI_SOCKET:-}" || -n "${HYPRLAND_INSTANCE_SIGNATURE:-}" ]]; then
  IN_SESSION=1
fi

UINPUT_RW=0
if [[ -r /dev/uinput && -w /dev/uinput ]]; then
  UINPUT_RW=1
fi

if [[ "$IN_SESSION" -eq 1 && "$UINPUT_RW" -eq 1 ]]; then
  info "Running cevd setup (writes unit, enables cevd.service, imports session env)"
  "$INSTALL_PATH" setup -y --no-pair && set_step 5 "done" || {
    warn "cevd setup returned non-zero; run 'cevd setup' manually inside your session"
    set_step 5 "warn"
  }
else
  [[ "$IN_SESSION" -eq 0 ]] && warn "Not inside a Wayland session; installing service without starting it"
  [[ "$UINPUT_RW" -eq 0 ]] && warn "/dev/uinput not writable by '$TARGET_USER' yet (log out & back in for input group)"
  "$INSTALL_PATH" install-service --no-start || warn "Could not write systemd user unit"
  set_step 5 "warn"
fi

# ---------------------------------------------------------------------------
# 6. Pairing
# ---------------------------------------------------------------------------
set_step 6 "running"
if [[ "$IN_SESSION" -eq 1 && "$UINPUT_RW" -eq 1 && "$NO_PAIR" -eq 0 ]]; then
  info "Opening pairing window (QR + 6-digit PIN)"
  "$INSTALL_PATH" pair && set_step 6 "done" || {
    warn "Could not open pairing window; run 'cevd pair' inside your session"
    set_step 6 "warn"
  }
else
  set_step 6 "skip"
fi

# ---------------------------------------------------------------------------
# Final Summary
# ---------------------------------------------------------------------------
if [[ "$NON_INTERACTIVE" -eq 0 ]]; then
  draw_status
fi

ok "CeV setup complete: ${INSTALL_PATH}"
"$INSTALL_PATH" status || true
echo
printf '%sCompositor tips (%s):%s\n' "$BOLD" "$COMPOSITOR" "$RESET"
if [[ "$COMPOSITOR" == "niri" || "$COMPOSITOR" == "both" ]]; then
  echo "  • Niri: cevd auto-detects \$NIRI_SOCKET. Run inside Niri so systemctl --user gets session env."
fi
if [[ "$COMPOSITOR" == "hyprland" || "$COMPOSITOR" == "both" ]]; then
  echo "  • Hyprland: cevd supports both Hyprland Lua (hl.dsp.*) and legacy .conf dispatchers."
fi
echo
echo "Next steps:"
if [[ "$USER_INSTALL" -eq 1 ]] && [[ ":${PATH}:" != *":${HOME}/.local/bin:"* ]]; then
  echo "  - Add ~/.local/bin to PATH: export PATH=\"\$HOME/.local/bin:\$PATH\""
fi
if [[ "$IN_SESSION" -eq 0 || "$NEED_RELOGIN" -eq 1 ]]; then
  echo "  1. Log out and back into your Wayland session (Niri / Hyprland) for input group access."
  echo "  2. Run: cevd setup -y    (starts cevd.service and prints pairing QR/PIN)"
elif [[ "$NO_PAIR" -eq 1 ]]; then
  echo "  - Run: cevd pair         (prints pairing QR/PIN)"
fi
echo "  - Install the CeV Android APK from: https://github.com/${REPO}/releases"
