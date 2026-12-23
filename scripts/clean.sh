#!/usr/bin/env bash
# Remove build artifacts (Gradle/Kotlin/CMake/Xcode) from this repo.
# Sources, .git, .idea, keystore, local.properties and version.properties are never touched.
#
# Usage: scripts/clean.sh [--dry-run] [-y|--yes] [-h|--help]
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")" && pwd -P)"
ROOT="$(cd "${SCRIPT_DIR}/.." && pwd -P)"

# Paths relative to the repo root. Fixed list, no globs.
TARGETS=(
  "build"
  "app/build"
  "common/build"
  "desktopbrowser/build"
  "duoscreen/build"
  "obd/build"
  "whisper/build"
  "whisper/.cxx"
  ".gradle"
  ".kotlin"
  "ios/build"
  "ios/DerivedData"
)

DRY_RUN=0
ASSUME_YES=0

usage() {
  cat <<'EOF'
Usage: scripts/clean.sh [--dry-run] [-y|--yes] [-h|--help]

Removes build artifacts: build/ of the root and each Gradle module
(app, common, desktopbrowser, duoscreen, obd, whisper), whisper/.cxx,
.gradle, .kotlin, ios/build, ios/DerivedData.

  --dry-run   list what would be removed, delete nothing
  -y, --yes   do not ask for confirmation
  -h, --help  show this help
EOF
}

for arg in "$@"; do
  case "${arg}" in
    --dry-run) DRY_RUN=1 ;;
    -y|--yes) ASSUME_YES=1 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: ${arg}" >&2; usage >&2; exit 2 ;;
  esac
done

FOUND=()
for rel in "${TARGETS[@]}"; do
  path="${ROOT}/${rel}"
  # Skip missing paths and symlinks (never follow a link out of the repo).
  if [ -L "${path}" ] || [ ! -e "${path}" ]; then
    continue
  fi
  real="$(cd "${path}" && pwd -P)"
  case "${real}" in
    "${ROOT}"/*) FOUND+=("${path}") ;;
    *) echo "Skipping outside repo: ${path}" >&2 ;;
  esac
done

if [ "${#FOUND[@]}" -eq 0 ]; then
  echo "Nothing to clean."
  exit 0
fi

echo "Repo root: ${ROOT}"
if [ "${DRY_RUN}" -eq 1 ]; then
  echo "Dry run. Would remove:"
else
  echo "Will remove:"
fi
for p in "${FOUND[@]}"; do
  echo "  ${p#"${ROOT}"/}"
done

if [ "${DRY_RUN}" -eq 1 ]; then
  exit 0
fi

if [ "${ASSUME_YES}" -ne 1 ]; then
  printf 'Proceed? [y/N] '
  read -r reply || reply=""
  case "${reply}" in
    y|Y|yes|YES) ;;
    *) echo "Aborted."; exit 1 ;;
  esac
fi

for p in "${FOUND[@]}"; do
  rm -rf -- "${p}"
  echo "Removed ${p#"${ROOT}"/}"
done
echo "Clean done."
