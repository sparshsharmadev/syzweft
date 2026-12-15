#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"
MATRIX="${SCRIPT_DIR}/spec_matrix.json"

MODE="dry-run"
TIER="all"
PLATFORM="all"
PROFILE="debug"
OUT_DIR=""

usage() {
  cat <<'EOF'
Usage: bash tests/e2e/run_all.sh [options]
  --mode <dry-run|baseline|full>    Execution mode (default: dry-run)
  --tier <1|2|3|4|all>              Tier filter (default: all)
  --platform <desktop|cli|android|all>  Platform filter (default: all)
  --profile <debug|release>         Cargo binary profile (default: debug)
  --out-dir <dir>                   Report output directory (default: target/e2e-reports/<timestamp>)
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode) MODE="${2:?}"; shift 2 ;;
    --tier) TIER="${2:?}"; shift 2 ;;
    --platform) PLATFORM="${2:?}"; shift 2 ;;
    --profile) PROFILE="${2:?}"; shift 2 ;;
    --out-dir) OUT_DIR="${2:?}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

case "${MODE}" in dry-run|baseline|full) ;; *) echo "Invalid --mode: ${MODE}" >&2; exit 2 ;; esac
case "${TIER}" in 1|2|3|4|all) ;; *) echo "Invalid --tier: ${TIER}" >&2; exit 2 ;; esac
case "${PLATFORM}" in desktop|cli|android|all) ;; *) echo "Invalid --platform: ${PLATFORM}" >&2; exit 2 ;; esac
case "${PROFILE}" in debug|release) ;; *) echo "Invalid --profile: ${PROFILE}" >&2; exit 2 ;; esac

if [[ -z "${OUT_DIR}" ]]; then
  TS="$(date -u +%Y%m%dT%H%M%SZ)"
  OUT_DIR="${REPO_ROOT}/target/e2e-reports/${TS}"
fi
mkdir -p "${OUT_DIR}"

echo "[run_all] Validating spec_matrix.json parity & thresholds..."
python3 - "${MATRIX}" <<'PY'
import json, sys
from collections import Counter, defaultdict

matrix = json.load(open(sys.argv[1], encoding="utf-8"))
features = matrix["features"]
assert len(features) == 20, f"Expected 20 features, got {len(features)}"
required_keys = {"id", "tier", "feature", "title", "platform", "runner", "requirements"}

t1 = defaultdict(int)
t2 = defaultdict(int)
tiers = Counter()
seen = set()

for entry in matrix["tests"]:
    missing = required_keys - set(entry.keys())
    assert not missing, f"Entry {entry.get('id')} missing keys: {missing}"
    tid = entry["id"]
    assert tid not in seen, f"Duplicate test ID: {tid}"
    seen.add(tid)
    assert entry["feature"] in features, f"Unknown feature {entry['feature']} on {tid}"
    assert entry["platform"] in {"desktop", "cli", "android"}, f"Invalid platform on {tid}"
    assert entry["runner"] in {"desktop_tiers.cjs", "cli_transfer_tiers.py", "android_device_e2e.py"}
    assert entry["requirements"], f"Empty requirements on {tid}"
    tiers[entry["tier"]] += 1
    if entry["tier"] == 1:
        t1[entry["feature"]] += 1
    elif entry["tier"] == 2:
        t2[entry["feature"]] += 1

for fid in features:
    assert t1[fid] >= 5, f"Feature {fid} has {t1[fid]} Tier 1 tests (<5)"
    assert t2[fid] >= 5, f"Feature {fid} has {t2[fid]} Tier 2 tests (<5)"

assert tiers[3] >= 22, f"Tier 3 total {tiers[3]} < 22"
assert tiers[4] >= 15, f"Tier 4 total {tiers[4]} < 15"
print(f"[run_all] Matrix OK: total={len(seen)} T1={tiers[1]} T2={tiers[2]} T3={tiers[3]} T4={tiers[4]}")
PY

OVERALL_RC=0
DESKTOP_REPORT="${OUT_DIR}/desktop_report.json"
CLI_REPORT="${OUT_DIR}/cli_report.json"
ANDROID_REPORT="${OUT_DIR}/android_report.json"

run_step() {
  local name="$1"; shift
  echo "[run_all] Running ${name}: $*"
  set +e
  "$@"
  local rc=$?
  set -e
  if [[ ${rc} -ne 0 ]]; then
    echo "[run_all] ${name} exited with code ${rc}" >&2
    OVERALL_RC=1
  fi
}

if [[ "${PLATFORM}" == "desktop" || "${PLATFORM}" == "all" ]]; then
  run_step "desktop_tiers.cjs" node "${SCRIPT_DIR}/desktop_tiers.cjs" \
    --mode "${MODE}" \
    --tier "${TIER}" \
    --profile "${PROFILE}" \
    --screenshots "${OUT_DIR}/screenshots/desktop" \
    --report "${DESKTOP_REPORT}"
fi

if [[ "${PLATFORM}" == "cli" || "${PLATFORM}" == "all" ]]; then
  run_step "cli_transfer_tiers.py" python3 "${SCRIPT_DIR}/cli_transfer_tiers.py" \
    --mode "${MODE}" \
    --tier "${TIER}" \
    --profile "${PROFILE}" \
    --report "${CLI_REPORT}"
fi

if [[ "${PLATFORM}" == "android" || "${PLATFORM}" == "all" ]]; then
  ANDROID_MODE="${MODE}"
  if [[ "${MODE}" == "baseline" ]]; then
    ANDROID_MODE="dry-run"
  fi
  run_step "android_device_e2e.py" python3 "${SCRIPT_DIR}/android_device_e2e.py" \
    --mode "${ANDROID_MODE}" \
    --tier "${TIER}" \
    --artifacts "${OUT_DIR}/screenshots/android" \
    --desktop-bin "${REPO_ROOT}/target/${PROFILE}/syzweft-desktop" \
    --report "${ANDROID_REPORT}"
fi

python3 - "${OUT_DIR}" "${MODE}" "${TIER}" "${PLATFORM}" "${PROFILE}" "${MATRIX}" <<'PY'
import json, sys
from pathlib import Path

out_dir = Path(sys.argv[1])
mode, tier, platform, profile = sys.argv[2:6]
matrix = json.loads(Path(sys.argv[6]).read_text(encoding="utf-8"))

suites = {}
total_passed = 0
total_failed = 0
total_selected = 0

for name, fname in [
    ("desktop", "desktop_report.json"),
    ("cli", "cli_report.json"),
    ("android", "android_report.json"),
]:
    p = out_dir / fname
    if p.is_file():
        data = json.loads(p.read_text(encoding="utf-8"))
        suites[name] = {
            "runner": data.get("runner"),
            "selected_count": data.get("selected_count", 0),
            "passed": data.get("passed", 0),
            "failed": data.get("failed", 0),
        }
        total_selected += data.get("selected_count", 0)
        total_passed += data.get("passed", 0)
        total_failed += data.get("failed", 0)

summary = {
    "mode": mode,
    "tier": tier,
    "platform": platform,
    "profile": profile,
    "matrix_total": len(matrix["tests"]),
    "selected_total": total_selected,
    "passed": total_passed,
    "failed": total_failed,
    "suites": suites,
}
(out_dir / "summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")

md = [
    "# Syzweft E2E Summary Report",
    "",
    f"- **Mode**: `{mode}`",
    f"- **Tier**: `{tier}`",
    f"- **Platform**: `{platform}`",
    f"- **Profile**: `{profile}`",
    f"- **Matrix Total**: `{len(matrix['tests'])}`",
    f"- **Selected / Passed / Failed**: `{total_selected}` / `{total_passed}` / `{total_failed}`",
    "",
    "## Suite Breakdown",
    "| Suite | Runner | Selected | Passed | Failed |",
    "|---|---|---:|---:|---:|",
]
for k, v in suites.items():
    md.append(f"| {k} | `{v['runner']}` | {v['selected_count']} | {v['passed']} | {v['failed']} |")
(out_dir / "summary.md").write_text("\n".join(md) + "\n", encoding="utf-8")
print(f"[run_all] Reports written to {out_dir}/summary.json and summary.md")
PY

exit "${OVERALL_RC}"
