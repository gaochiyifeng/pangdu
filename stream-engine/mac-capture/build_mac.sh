#!/usr/bin/env bash
# Build & package PangduStream macOS Host (.app bundle + universal/arch ZIP + DMG)
# Requires macOS 13+ with Xcode Command Line Tools & Go 1.22+.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
ARCH="${1:-$(uname -m)}"
GOARCH="arm64"
if [[ "$ARCH" == "x86_64" || "$ARCH" == "amd64" ]]; then
  GOARCH="amd64"
  ARCH="x86_64"
fi

DIST_DIR="${ROOT_DIR}/mac-capture/dist/${ARCH}"
APP_DIR="${DIST_DIR}/PangduStream.app"
rm -rf "${DIST_DIR}"
mkdir -p "${APP_DIR}/Contents/MacOS" "${APP_DIR}/Contents/Resources"

echo "[1/3] Building Swift ScreenCaptureKit + VideoToolbox capture engine (${ARCH})..."
(cd "${ROOT_DIR}/mac-capture" && swift build -c release --arch "${ARCH}")
CAP_BIN="$(cd "${ROOT_DIR}/mac-capture" && swift build -c release --arch "${ARCH}" --show-bin-path)/pangdu-stream-cap"
cp "${CAP_BIN}" "${APP_DIR}/Contents/MacOS/pangdu-stream-cap"
chmod +x "${APP_DIR}/Contents/MacOS/pangdu-stream-cap"

echo "[2/3] Building pure-Go PangduStream Host daemon (darwin/${GOARCH})..."
(cd "${ROOT_DIR}/net-engine" && CGO_ENABLED=0 GOOS=darwin GOARCH="${GOARCH}" go build -ldflags="-s -w" -o "${APP_DIR}/Contents/MacOS/pangdu-stream-host" ./cmd/pangdu-stream-host)
chmod +x "${APP_DIR}/Contents/MacOS/pangdu-stream-host"

cat > "${APP_DIR}/Contents/MacOS/pangdu-mac-launcher" <<'LAUNCHER'
#!/usr/bin/env bash
# PangduStream macOS Launcher:
# - Per-install CSPRNG 9-digit device code + 12-char strong random access password
# - Password stored in macOS Keychain (0600 fallback file only if Keychain unavailable), never in host.env
# - Historical upgrade guard: detects revoked legacy default password and blocks remote listening until rotated
# - Passes password to pangdu-stream-host via stdin pipe (-password-stdin), never via CLI argv
set -euo pipefail
umask 077

BIN_DIR="$(cd "$(dirname "$0")" && pwd)"
CFG_DIR="${PANGDU_CFG_DIR:-${HOME}/Library/Application Support/PangduStream}"
mkdir -p "${CFG_DIR}"
chmod 700 "${CFG_DIR}"
CFG_FILE="${CFG_DIR}/host.env"
PW_FALLBACK_FILE="${CFG_DIR}/.host-password"
KEYCHAIN_SERVICE="${PANGDU_KEYCHAIN_SERVICE:-cn.pangdu.stream.host}"
KEYCHAIN_ACCOUNT="access-password"
REVOKED_LEGACY_SHA256="d3ee7763249af95d30a30eef3966af75785356aba684cd1d9f10e90bc80f61e2"

PYTHON_BIN=""
for cand in /usr/bin/python3 "$(command -v python3 2>/dev/null || true)"; do
  if [[ -n "${cand}" && -x "${cand}" ]]; then
    PYTHON_BIN="${cand}"
    break
  fi
done

generate_device_code() {
  if [[ -n "${PYTHON_BIN}" ]]; then
    "${PYTHON_BIN}" -c 'import secrets; print(secrets.randbelow(900000000) + 100000000)'
  else
    local raw
    raw="$(od -An -N4 -tu4 /dev/urandom | tr -d '[:space:]')"
    echo "$((100000000 + (raw % 900000000)))"
  fi
}

generate_strong_password() {
  if [[ -n "${PYTHON_BIN}" ]]; then
    "${PYTHON_BIN}" - <<'PY'
import secrets
upper = "ABCDEFGHJKLMNPQRSTUVWXYZ"
lower = "abcdefghjkmnpqrstuvwxyz"
digits = "23456789"
pool = upper + lower + digits
chars = [secrets.choice(upper), secrets.choice(lower), secrets.choice(digits)]
chars += [secrets.choice(pool) for _ in range(9)]
for i in range(len(chars) - 1, 0, -1):
    j = secrets.randbelow(i + 1)
    chars[i], chars[j] = chars[j], chars[i]
print("".join(chars))
PY
  else
    LC_ALL=C tr -dc 'A-Za-z2-9' </dev/urandom | head -c 12
    echo ""
  fi
}

sha256_lower_trim() {
  local val="$1"
  if [[ -n "${PYTHON_BIN}" ]]; then
    printf '%s' "${val}" | "${PYTHON_BIN}" -c 'import hashlib, sys; s = sys.stdin.read().strip().lower().encode("utf-8"); print(hashlib.sha256(s).hexdigest())'
  elif command -v shasum >/dev/null 2>&1; then
    printf '%s' "${val}" | tr '[:upper:]' '[:lower:]' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//' | shasum -a 256 | awk '{print $1}'
  else
    printf '%s' "${val}" | tr '[:upper:]' '[:lower:]' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//' | sha256sum | awk '{print $1}'
  fi
}

is_revoked_legacy_password() {
  local val="$1"
  [[ -z "${val}" ]] && return 1
  [[ "$(sha256_lower_trim "${val}")" == "${REVOKED_LEGACY_SHA256}" ]]
}

save_secret_password() {
  local pw="$1"
  if [[ "${PANGDU_NO_KEYCHAIN:-0}" != "1" ]] && command -v security >/dev/null 2>&1; then
    if security add-generic-password -U -s "${KEYCHAIN_SERVICE}" -a "${KEYCHAIN_ACCOUNT}" -w "${pw}" >/dev/null 2>&1; then
      rm -f "${PW_FALLBACK_FILE}"
      return 0
    fi
  fi
  local tmp="${PW_FALLBACK_FILE}.tmp.$$"
  printf '%s\n' "${pw}" > "${tmp}"
  chmod 600 "${tmp}"
  mv -f "${tmp}" "${PW_FALLBACK_FILE}"
}

load_secret_password() {
  local pw=""
  if [[ "${PANGDU_NO_KEYCHAIN:-0}" != "1" ]] && command -v security >/dev/null 2>&1; then
    pw="$(security find-generic-password -s "${KEYCHAIN_SERVICE}" -a "${KEYCHAIN_ACCOUNT}" -w 2>/dev/null || true)"
  fi
  if [[ -z "${pw}" && -f "${PW_FALLBACK_FILE}" ]]; then
    IFS= read -r pw < "${PW_FALLBACK_FILE}" || true
  fi
  printf '%s' "${pw}"
}

write_clean_host_env() {
  local tmp="${CFG_FILE}.tmp.$$"
  cat > "${tmp}" <<EOF
PANGDU_DEVICE_CODE="${PANGDU_DEVICE_CODE}"
PANGDU_SERVER="${PANGDU_SERVER:-}"
PANGDU_RELAY="${PANGDU_RELAY:-}"
PANGDU_LISTEN="${PANGDU_LISTEN:-:21128}"
EOF
  chmod 600 "${tmp}"
  mv -f "${tmp}" "${CFG_FILE}"
}

has_gui() {
  [[ "${PANGDU_HEADLESS:-0}" != "1" ]] && command -v osascript >/dev/null 2>&1
}

show_credentials_dialog() {
  local title="$1"
  local subtitle="$2"
  local code="$3"
  local pw="$4"
  if has_gui; then
    osascript - "${title}" "${subtitle}" "${code}" "${pw}" <<'OSA' >/dev/null 2>&1 || true
on run argv
  set dlgTitle to item 1 of argv
  set subText to item 2 of argv
  set devCode to item 3 of argv
  set accPw to item 4 of argv
  display dialog (subText & return & return & "设备码：" & devCode & return & "访问密码：" & accPw & return & return & "密码已安全存入本机钥匙串，可在手机端输入后远程连接。") with title dlgTitle buttons {"已记录，启动远控"} default button 1
end run
OSA
  fi
}

prompt_mandatory_password_rotation() {
  local code="$1"
  if ! has_gui; then
    if [[ -n "${PANGDU_NEW_PASSWORD:-}" ]]; then
      if [[ "${#PANGDU_NEW_PASSWORD}" -lt 8 ]] || is_revoked_legacy_password "${PANGDU_NEW_PASSWORD}"; then
        echo "[SECURITY] PANGDU_NEW_PASSWORD must be at least 8 characters and cannot reuse the revoked legacy default password." >&2
        return 78
      fi
      ACCESS_PASSWORD="${PANGDU_NEW_PASSWORD}"
      return 0
    fi
    if [[ "${PANGDU_AUTO_ROTATE_LEGACY:-0}" == "1" ]]; then
      ACCESS_PASSWORD="$(generate_strong_password)"
      echo "[SECURITY] Legacy default password rotated automatically for device ${code}; saved to Keychain/0600 store." >&2
      return 0
    fi
    echo "[SECURITY] Revoked legacy default password detected in existing macOS configuration." >&2
    echo "[SECURITY] Remote access is blocked until you rotate the password (interactive GUI, PANGDU_NEW_PASSWORD, or PANGDU_AUTO_ROTATE_LEGACY=1)." >&2
    return 78
  fi

  while true; do
    local res
    res="$(osascript <<'OSA' 2>/dev/null || echo "__CANCELLED__"
try
  set r to display dialog "检测到旧版固定默认远控密码，存在高危未授权风险，已强制拦截远控监听。" & return & return & "请立即输入新密码（至少 8 位），或点击「自动生成强密码」：" default answer "" with hidden answer with title "胖嘟安全升级 · 必须修改密码" buttons {"退出", "自动生成强密码", "保存新密码"} default button "自动生成强密码"
  if button returned of r is "自动生成强密码" then
    return "__AUTO__"
  else if button returned of r is "保存新密码" then
    return "__CUSTOM__:" & (text returned of r)
  else
    return "__CANCELLED__"
  end if
on error
  return "__CANCELLED__"
end try
OSA
)"
    if [[ "${res}" == "__AUTO__" ]]; then
      ACCESS_PASSWORD="$(generate_strong_password)"
      show_credentials_dialog "胖嘟安全升级完成" "已为您生成全新的独立随机强密码并移除旧密码：" "${code}" "${ACCESS_PASSWORD}"
      return 0
    elif [[ "${res}" == __CUSTOM__:* ]]; then
      local candidate="${res#__CUSTOM__:}"
      if [[ "${#candidate}" -lt 8 ]] || is_revoked_legacy_password "${candidate}"; then
        osascript -e 'display alert "密码不符合安全要求" message "新密码必须至少 8 位，且不能使用旧版默认密码。" as warning' >/dev/null 2>&1 || true
        continue
      fi
      ACCESS_PASSWORD="${candidate}"
      return 0
    else
      echo "[SECURITY] User cancelled mandatory password rotation; refusing to start remote listener." >&2
      return 78
    fi
  done
}

PANGDU_DEVICE_CODE=""
PANGDU_PASSWORD=""
PANGDU_SERVER=""
PANGDU_RELAY=""
PANGDU_LISTEN=":21128"
ACCESS_PASSWORD=""

if [[ ! -f "${CFG_FILE}" ]]; then
  PANGDU_DEVICE_CODE="$(generate_device_code)"
  ACCESS_PASSWORD="$(generate_strong_password)"
  save_secret_password "${ACCESS_PASSWORD}"
  write_clean_host_env
  show_credentials_dialog "胖嘟桌面版 (macOS) 首次安全初始化" "已为本机生成独立 9 位设备码与 12 位随机强密码：" "${PANGDU_DEVICE_CODE}" "${ACCESS_PASSWORD}"
else
  chmod 600 "${CFG_FILE}" || true
  # shellcheck disable=SC1090
  source "${CFG_FILE}"
  if [[ ! "${PANGDU_DEVICE_CODE}" =~ ^[0-9]{9}$ ]]; then
    PANGDU_DEVICE_CODE="$(generate_device_code)"
  fi
  LEGACY_ENV_PW="${PANGDU_PASSWORD:-}"
  STORED_PW="$(load_secret_password)"

  if is_revoked_legacy_password "${LEGACY_ENV_PW}" || is_revoked_legacy_password "${STORED_PW}"; then
    prompt_mandatory_password_rotation "${PANGDU_DEVICE_CODE}" || exit 78
    save_secret_password "${ACCESS_PASSWORD}"
    write_clean_host_env
  elif [[ -n "${LEGACY_ENV_PW}" ]]; then
    if [[ "${#LEGACY_ENV_PW}" -lt 4 ]]; then
      prompt_mandatory_password_rotation "${PANGDU_DEVICE_CODE}" || exit 78
    else
      ACCESS_PASSWORD="${LEGACY_ENV_PW}"
    fi
    save_secret_password "${ACCESS_PASSWORD}"
    write_clean_host_env
  elif [[ -n "${STORED_PW}" ]]; then
    ACCESS_PASSWORD="${STORED_PW}"
    if grep -q '^PANGDU_PASSWORD=' "${CFG_FILE}" 2>/dev/null; then
      write_clean_host_env
    fi
  else
    ACCESS_PASSWORD="$(generate_strong_password)"
    save_secret_password "${ACCESS_PASSWORD}"
    write_clean_host_env
    show_credentials_dialog "胖嘟桌面版 (macOS) 密码初始化" "已为本机生成独立随机强密码：" "${PANGDU_DEVICE_CODE}" "${ACCESS_PASSWORD}"
  fi
fi

# Final hard safety barrier before launching host daemon
if [[ "${#ACCESS_PASSWORD}" -lt 4 ]] || is_revoked_legacy_password "${ACCESS_PASSWORD}"; then
  echo "[SECURITY] Refusing to launch pangdu-stream-host with invalid or revoked password." >&2
  exit 78
fi
unset PANGDU_PASSWORD LEGACY_ENV_PW STORED_PW PANGDU_NEW_PASSWORD

HOST_NAME="$(scutil --get ComputerName 2>/dev/null || hostname)"
ARGS=(-listen "${PANGDU_LISTEN:-:21128}" -device-code "${PANGDU_DEVICE_CODE}" -password-stdin -host-name "${HOST_NAME}" -cap-exe "${BIN_DIR}/pangdu-stream-cap")
[[ -n "${PANGDU_SERVER:-}" ]] && ARGS+=(-server "${PANGDU_SERVER}")
[[ -n "${PANGDU_RELAY:-}" ]] && ARGS+=(-relay "${PANGDU_RELAY}")

printf '%s\n' "${ACCESS_PASSWORD}" | "${BIN_DIR}/pangdu-stream-host" "${ARGS[@]}"
LAUNCHER
chmod +x "${APP_DIR}/Contents/MacOS/pangdu-mac-launcher"

cat > "${APP_DIR}/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleExecutable</key><string>pangdu-mac-launcher</string>
  <key>CFBundleIdentifier</key><string>cn.pangdu.stream.mac</string>
  <key>CFBundleName</key><string>PangduStream</string>
  <key>CFBundleDisplayName</key><string>胖嘟桌面版 (macOS)</string>
  <key>CFBundleVersion</key><string>36</string>
  <key>CFBundleShortVersionString</key><string>0.014</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>LSMinimumSystemVersion</key><string>13.0</string>
  <key>NSHighResolutionCapable</key><true/>
  <key>NSScreenCaptureUsageDescription</key><string>胖嘟需要「屏幕录制」权限以 60FPS 端到端加密串流本机桌面。</string>
</dict>
</plist>
PLIST

echo "[3/3] Packaging ZIP & DMG..."
(cd "${DIST_DIR}" && zip -qry "PangduStream-macOS-${ARCH}.zip" "PangduStream.app")
if command -v hdiutil >/dev/null 2>&1; then
  hdiutil create -volname "PangduStream macOS" -srcfolder "${APP_DIR}" -ov -format UDZO "${DIST_DIR}/PangduStream-macOS-${ARCH}.dmg" >/dev/null
fi
ls -lh "${DIST_DIR}"
