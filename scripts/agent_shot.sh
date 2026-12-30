#!/usr/bin/env bash
# Capture WildString screenshots for agents through one entry point.
#
# docs/screenshot-matrix.md is the source of truth. Each row declares a platform, page, state,
# themes, widths, layer and the trigger that produces it. This script only drives the existing
# triggers and copies their files into a clean output directory; it never edits the app or the
# test suites.
#
#   scripts/agent_shot.sh web        deterministic capture through Playwright (quick layer)
#   scripts/agent_shot.sh android    instrumented capture on the connected emulator (quick)
#
# --window prints review instructions only. --list never captures or clears existing output.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MATRIX="$ROOT/docs/screenshot-matrix.md"

if [ -n "${ANDROID_PHONE_AVD:-}" ]; then
  ANDROID_PHONE_AVD="$ANDROID_PHONE_AVD"
elif [ -f "$HOME/.android/avd/WildString_Pixel_API35.avd/config.ini" ]; then
  ANDROID_PHONE_AVD="WildString_Pixel_API35"
else
  ANDROID_PHONE_AVD="wildstring-phone"
fi
if [ -n "${ANDROID_PAD_AVD:-}" ]; then
  ANDROID_PAD_AVD="$ANDROID_PAD_AVD"
elif [ -f "$HOME/.android/avd/WildString_Tablet_API35.avd/config.ini" ]; then
  ANDROID_PAD_AVD="WildString_Tablet_API35"
else
  ANDROID_PAD_AVD="wildstring-pad"
fi
ANDROID_RAW="$ROOT/artifacts/android-instrumented"
ANDROID_CLASS="PodcastResumeUiTest"

usage() {
  cat <<'USAGE'
Usage: scripts/agent_shot.sh <platform> [--quick|--window] [--state a,b] [--list]

platform: web | android
  --quick    deterministic capture layer (the default; the only layer that runs)
  --window   print window review instructions; runs nothing
  --state    only rows whose page, page-state or state matches one of the comma-separated values
  --list     list matching rows with quick or manual coverage, without capturing

Set ANDROID_SERIAL to select a specific test device.

Exit status is non-zero when a required (quick) state is missing or a capture step fails.
USAGE
}

print_window_check() {
  cat <<'MANUAL'

# Window review instructions only. Inspect the running app for focus, insets and motion.
Web: use the affected Playwright scenario and check the same path with the keyboard.
PWA: verify standalone behavior in an installed window when relevant.

Android: the same instrumented capture as the quick layer, on one device.
  adb devices                                             # confirm the serial
  ANDROID_SERIAL=<serial> make android-instrumented-test ANDROID_TEST_CLASSES=PodcastResumeUiTest
  # PNGs land in artifacts/android-instrumented/iteration-1/attempt-<N>/screenshots/<Class>/
  # A one-off full-screen grab instead: adb -s <serial> exec-out screencap -p > out.png

Use AGENTS.md for review scope and DESIGN.md for the relevant screen guide.
MANUAL
}

if [ $# -eq 0 ]; then
  usage
  print_window_check
  exit 0
fi

case "$1" in
  -h | --help)
    usage
    print_window_check
    exit 0
    ;;
esac

PLATFORM="$1"
shift

LIST=0
WINDOW=0
STATE_FILTER=""

while [ $# -gt 0 ]; do
  case "$1" in
    --quick) ;;
    --window) WINDOW=1 ;;
    --list) LIST=1 ;;
    --state) shift; STATE_FILTER="${1:-}"; [ -n "$STATE_FILTER" ] || { usage >&2; exit 2; } ;;
    --state=?*) STATE_FILTER="${1#--state=}" ;;
    -h | --help) usage; print_window_check; exit 0 ;;
    *)
      echo "Unknown argument: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

case "$PLATFORM" in
  web | android) ;;
  *)
    echo "Unknown platform: $PLATFORM (expected web or android)" >&2
    exit 2
    ;;
esac

if [ "$WINDOW" = "1" ]; then
  print_window_check
  exit 0
fi

OUT="$ROOT/artifacts/shots/$PLATFORM"

# Select once so listing, collection and required-file checks use the same rows.
rows="$(awk -v platform="$PLATFORM" -v filter="$STATE_FILTER" '
  BEGIN { count = split(filter, keys, ",") }
  /^\| platform \|/ { in_table = 1; next }
  in_table && !/^\|/ { in_table = 0 }
  in_table {
    gsub(/^ *\| */, ""); gsub(/ *\| *$/, "")
    split($0, f, " *\\| *")
    if (f[1] != platform) next
    selected = (filter == "")
    for (i = 1; i <= count; i++) {
      if (keys[i] == f[2] || keys[i] == f[3] || keys[i] == (f[2] "-" f[3])) {
        matched[i] = selected = 1
      }
    }
    if (selected) printf "%s\t%s\t%s\t%s\t%s\t%s\t%s\n", f[2], f[3], f[4], f[5], f[6], f[7], f[8]
  }
  END {
    for (i = 1; filter != "" && i <= count; i++) if (!matched[i]) {
      print "Unknown " platform " screenshot state: " keys[i] > "/dev/stderr"
      exit 2
    }
  }
' "$MATRIX")"
[ -n "$rows" ] || { echo "No $PLATFORM rows in $MATRIX" >&2; exit 2; }

if [ "$LIST" = 1 ]; then
  echo "# $PLATFORM rows (docs/screenshot-matrix.md)"
  awk -F'\t' '{printf "  %-6s %-22s %-22s %-10s %-12s %s\n", $5, $1, $2, $3, $4, $6}' <<<"$rows"
  exit 0
fi

mkdir -p "$ROOT/artifacts/shots"
# Stale files from a previous run (a Phone capture mixed into a Pad run) must never survive.
rm -rf "${OUT:?}"
mkdir -p "$OUT"
STAGING="$(mktemp -d "${TMPDIR:-/tmp}/wildstring-shots.XXXXXX")"
trap 'rm -rf "$STAGING"' EXIT

echo "==> $PLATFORM quick layer -> artifacts/shots/$PLATFORM/"

# --- web -------------------------------------------------------------------

capture_web() {
  local spec="frontend/web/tests/podcast-progress.spec.ts"
  local only="续听界面桌面与手机浅深主题视觉证据"
  local log="$STAGING/playwright.log"
  echo "Building the Web bundle served by the fixture API"
  (cd "$ROOT" && make build-web >/dev/null) || return 1
  echo "Running Playwright: podcast-progress.spec.ts — $only"
  if ! (cd "$ROOT/frontend/web" &&
    WILDSTRING_TEST_PODCAST=1 npx playwright test "$spec" --project=desktop --grep "$only" \
      >"$log" 2>&1); then
    tail -40 "$log" >&2 || true
    echo "Playwright run failed; the log tail is above." >&2
    return 1
  fi
  return 0
}

# --- android ---------------------------------------------------------------

avd_config() { printf '%s/.android/avd/%s.avd/config.ini' "$HOME" "$1"; }

# AGENTS.md §4: both benchmark AVDs must have hw.keyboard=yes so the computer keyboard works in
# the emulator window. A missing entry is a setup error, not something to work around.
check_avd_keyboard() {
  local avd="$1" config
  config="$(avd_config "$avd")"
  if [ ! -f "$config" ]; then
    echo "AVD $avd not found ($config); create the Phone 1080x1920 / Pad 2560x1600 AVDs per AGENTS.md §4." >&2
    return 1
  fi
  if ! grep -Eq '^[[:space:]]*hw\.keyboard[[:space:]]*=[[:space:]]*yes[[:space:]]*$' "$config"; then
    echo "AVD $avd is missing hw.keyboard=yes in $config." >&2
    echo "Add hw.keyboard=yes (and hw.keyboard.charmap=qwerty2), then restart the emulator." >&2
    return 1
  fi
}

serial_size() {
  adb -s "$1" shell wm size 2>/dev/null | sed -n 's/^Physical size: //p' | head -1
}

# Maps a serial to the matrix width token, or prints nothing for an unknown size.
serial_width_token() {
  case "$(serial_size "$1")" in
    1080x1920) echo phone ;;
    2560x1600) echo pad ;;
    *) echo "" ;;
  esac
}

running_serials() {
  adb devices | awk 'NR > 1 && $2 == "device" { print $1 }'
}

boot_avd() {
  local avd="$1" serial="$2" emulator deadline pid
  emulator="$(command -v emulator || true)"
  if [ -z "$emulator" ]; then
    echo "Android emulator binary not found; start $avd from Android Studio, then re-run." >&2
    return 1
  fi
  echo "No $avd-size device is connected. Booting $avd headless (no window) as $serial;"
  echo "this takes a few minutes and no user interaction is required." >&2
  local gpu="${WILDSTRING_EMULATOR_GPU:-swangle}"
  "$emulator" -avd "$avd" -port "${serial#emulator-}" -cores 4 -no-window -no-audio -no-boot-anim \
    -no-snapshot -no-metrics -gpu "$gpu" >"$STAGING/emulator-$avd.log" 2>&1 &
  pid=$!
  deadline=$((SECONDS + 300))
  while [ "$SECONDS" -lt "$deadline" ]; do
    if adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | grep -q '^1$'; then
      return 0
    fi
    if ! kill -0 "$pid" 2>/dev/null; then
      echo "Emulator $avd exited during boot:" >&2
      tail -20 "$STAGING/emulator-$avd.log" >&2 || true
      return 1
    fi
    sleep 5
  done
  echo "Emulator $avd did not finish booting within 300s." >&2
  return 1
}

capture_android() {
  local serial avd sdk
  sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
  [ -d "$sdk" ] || sdk="$HOME/Library/Android/sdk"
  local PATH="$PATH:$sdk/platform-tools:$sdk/emulator"
  command -v adb >/dev/null || { echo "Android platform-tools not found. Set ANDROID_HOME." >&2; return 1; }
  serial="${ANDROID_SERIAL:-$(running_serials | head -1)}"
  if [ -z "$serial" ]; then
    check_avd_keyboard "$ANDROID_PHONE_AVD" || return 1
    boot_avd "$ANDROID_PHONE_AVD" emulator-5554 || return 1
    serial="emulator-5554"
  elif ! running_serials | grep -Fxq "$serial"; then
    echo "Android device $serial is not connected." >&2
    return 1
  fi
  device_width="$(serial_width_token "$serial")"
  case "$device_width" in
    phone) avd="$ANDROID_PHONE_AVD" ;;
    pad) avd="$ANDROID_PAD_AVD" ;;
    *)
      echo "Device $serial reports unsupported size '$(serial_size "$serial")'." >&2
      return 1
      ;;
  esac
  check_avd_keyboard "$avd" || return 1
  echo "Capturing $device_width ($avd) on $serial"
  # A cold emulator spends its instrumentation startup loading dex; on a loaded host that alone
  # can trip the 20s process-start ANR ("Process crashed" before any test is discovered).
  # Precompiling both APKs costs about a minute and removes that failure. Opt-in so the script
  # never silently spends the time on a warm device: WILDSTRING_SHOT_PRECOMPILE=1.
  if [ "${WILDSTRING_SHOT_PRECOMPILE:-0}" = "1" ]; then
    echo "Precompiling the app and test APKs (WILDSTRING_SHOT_PRECOMPILE=1)"
    adb -s "$serial" shell cmd package compile -m speed -f com.wildstring.app.dev \
      >"$STAGING/compile-app.log" 2>&1 || true
    adb -s "$serial" shell cmd package compile -m speed -f com.wildstring.app.dev.test \
      >"$STAGING/compile-test.log" 2>&1 || true
  fi
  # Keep the runner's default one retry: the first instrumentation can crash while the device is
  # still settling, and losing the whole capture to that is not useful. Pin the device so a
  # second emulator cannot receive the install.
  if ! (cd "$ROOT" && ANDROID_SERIAL="$serial" make android-instrumented-test \
    ANDROID_TEST_CLASSES="$ANDROID_CLASS" ANDROID_TEST_REPEAT=1 ANDROID_TEST_RETRIES=1 \
    >"$STAGING/instrumented-$device_width.log" 2>&1); then
    tail -40 "$STAGING/instrumented-$device_width.log" >&2 || true
    echo "Instrumented run on $serial failed; the log tail is above." >&2
    return 1
  fi
  # This invocation runs one class once, with one possible retry. Use only its last attempt.
  local attempt
  attempt="$(python3 -c 'import json, sys; print(json.load(sys.stdin)[-1]["attempt"])' \
    < "$ANDROID_RAW/summary.json")" || return 1
  source_dir="$ANDROID_RAW/iteration-1/attempt-$attempt/screenshots/$ANDROID_CLASS"
}

# Match the names emitted by the existing tests. Themes, widths and captions live in the matrix.
source_stem() {
  case "$PLATFORM/$1/$2" in
    web/podcasts-show/normal) echo resume-show ;;
    web/resume-dialog/ask) echo resume-dialog ;;
    web/podcasts-show/conflict) echo resume-conflict ;;
    web/settings/podcast-resume) echo resume-settings ;;
    web/settings/podcast-resume-error) echo resume-settings-error ;;
    android/podcasts-show/normal) echo podcast-resume-show ;;
    android/podcasts-show/resume-notice) echo podcast-resume-show-notice ;;
    android/episode-menu/normal) echo podcast-resume-menu ;;
    android/episode-menu/completed) echo podcast-resume-menu-completed ;;
    android/ask-dialog/ask) echo podcast-resume-ask ;;
    android/player/conflict) echo podcast-resume-conflict ;;
    android/player/takeover) echo podcast-resume-takeover ;;
    android/settings/podcast-resume) echo podcast-resume-settings ;;
    *) echo "Missing capture mapping: $PLATFORM/$1/$2" >&2; return 1 ;;
  esac
}

index="$OUT/index.md"
source_dir="$ROOT/artifacts"
device_width=""
manual="$(awk -F'\t' '$5 == "manual" { print "| " $1 " | " $2 " | " $3 " | " $4 " | " $6 " |" }' <<<"$rows")"
quick="$(awk -F'\t' '$5 == "quick"' <<<"$rows")"
echo "# $PLATFORM screenshots" >"$index"
echo >>"$index"

# A failed trigger must never certify files left by an earlier run.
touch "$STAGING/started"
if [ -n "$quick" ] && ! "capture_$PLATFORM"; then
  echo "Capture failed. No screenshots verified." | tee -a "$index" >&2
  exit 1
fi

captured=0
required=0
{
  if [ -n "$device_width" ]; then
    echo "Captured device: $device_width. Other device widths were not tested."
    echo
  fi
  if [ -n "$quick" ]; then
    echo "| file | result | shows |"
    echo "| --- | --- | --- |"
    while IFS=$'\t' read -r page state themes widths layer how note; do
      stem="$(source_stem "$page" "$state")"
      for width in ${widths//,/ }; do
        if [ -n "$device_width" ] && [ "$width" != "$device_width" ]; then
          echo "| $page-$state ($width) | not tested | $note |"
          continue
        fi
        for theme in ${themes//,/ }; do
          source="$source_dir/$stem-$width-$theme.png"
          target="$page-$state-$theme-$width.png"
          required=$((required + 1))
          if [ -s "$source" ] && [ "$source" -nt "$STAGING/started" ]; then
            cp "$source" "$OUT/$target"
            echo "| [$target]($target) | captured | $note |"
            captured=$((captured + 1))
          else
            echo "| $target | missing or stale | $note |"
          fi
        done
      done
    done <<<"$quick"
    echo
    echo "Captured $captured of $required required screenshots for this run. Review the images separately."
  else
    echo "No automated captures selected."
  fi
  if [ -n "$manual" ]; then
    echo
    echo "## Manual rows (not tested by this script)"
    echo
    echo "| page | state | themes | widths | how |"
    echo "| --- | --- | --- | --- | --- |"
    echo "$manual"
  fi
} >>"$index"

echo "Index: ${index#"$ROOT"/}"
if [ "$captured" -ne "$required" ]; then
  echo "$((required - captured)) of $required required $PLATFORM screenshot(s) missing or stale." >&2
  exit 1
fi
echo "Captured $captured $PLATFORM screenshot(s)."
