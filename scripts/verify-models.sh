#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODEL_DIR="${ROOT_DIR}/models"
SPEC_FILE="${MODEL_DIR}/ChatDelivery.tla"

TLA_VERSION="v1.7.4"
TLA_URL="https://github.com/tlaplus/tlaplus/releases/download/${TLA_VERSION}/tla2tools.jar"
TLA_SHA256="936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"
CACHE_DIR="${TLA_CACHE_DIR:-${XDG_CACHE_HOME:-${HOME}/.cache}/tla2tools}"
JAR_PATH="${CACHE_DIR}/tla2tools-${TLA_VERSION}.jar"

LOG_DIR=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --log-dir)
      if [[ $# -lt 2 ]]; then
        echo "--log-dir requires a path" >&2
        exit 2
      fi
      LOG_DIR="$2"
      shift 2
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 2
      ;;
  esac
done

find_java() {
  if [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]]; then
    echo "${JAVA_HOME}/bin/java"
  elif command -v java >/dev/null 2>&1; then
    command -v java
  elif [[ -x "${HOME}/.local/jdk/bin/java" ]]; then
    echo "${HOME}/.local/jdk/bin/java"
  else
    echo "java not found (set JAVA_HOME or install JDK 17+)" >&2
    exit 1
  fi
}

verify_sha256() {
  local file="$1"
  local expected="$2"
  local actual=""
  if command -v sha256sum >/dev/null 2>&1; then
    actual="$(sha256sum "${file}" | awk '{print $1}')"
  elif command -v shasum >/dev/null 2>&1; then
    actual="$(shasum -a 256 "${file}" | awk '{print $1}')"
  else
    echo "sha256sum or shasum is required" >&2
    exit 1
  fi
  [[ "${actual}" == "${expected}" ]]
}

ensure_jar() {
  mkdir -p "${CACHE_DIR}"
  if [[ -f "${JAR_PATH}" ]] && verify_sha256 "${JAR_PATH}" "${TLA_SHA256}"; then
    return 0
  fi
  local tmp_jar="${JAR_PATH}.tmp.$$"
  if ! curl -fsSL -o "${tmp_jar}" "${TLA_URL}"; then
    rm -f "${tmp_jar}"
    echo "Failed to download ${TLA_URL}" >&2
    exit 1
  fi
  if ! verify_sha256 "${tmp_jar}" "${TLA_SHA256}"; then
    rm -f "${tmp_jar}"
    echo "SHA-256 mismatch for ${TLA_URL} (expected ${TLA_SHA256})" >&2
    exit 1
  fi
  mv "${tmp_jar}" "${JAR_PATH}"
}

JAVA_BIN="$(find_java)"
ensure_jar

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "${WORK_DIR}"' EXIT
if [[ -n "${LOG_DIR}" ]]; then
  mkdir -p "${LOG_DIR}"
fi

WORKERS="${TLC_WORKERS:-2}"

run_tlc() {
  local cfg="$1"
  local out_file="$2"
  local meta_dir="${WORK_DIR}/meta-${cfg%.cfg}"
  mkdir -p "${meta_dir}"
  set +e
  "${JAVA_BIN}" -XX:+UseParallelGC -cp "${JAR_PATH}" tlc2.TLC \
    -deadlock -workers "${WORKERS}" -metadir "${meta_dir}" \
    -config "${MODEL_DIR}/${cfg}" "${SPEC_FILE}" >"${out_file}" 2>&1
  local rc=$?
  set -e
  if [[ -n "${LOG_DIR}" ]]; then
    cp "${out_file}" "${LOG_DIR}/${cfg%.cfg}.log"
  fi
  return "${rc}"
}

expect_pass() {
  local cfg="$1"
  local min_distinct="$2"
  local label="$3"
  local out="${WORK_DIR}/${cfg%.cfg}.out"
  local rc=0
  run_tlc "${cfg}" "${out}" || rc=$?
  if [[ "${rc}" -eq 0 ]] && grep -q "Model checking completed. No error has been found." "${out}"; then
    local stats distinct
    stats="$(grep -E '^[0-9]+ states generated, [0-9]+ distinct states found' "${out}" | tail -n 1 || true)"
    distinct="$(printf '%s
' "${stats}" | sed -nE 's/^[0-9]+ states generated, ([0-9]+) distinct states found.*/\1/p')"
    if [[ -z "${distinct}" ]] || (( distinct < min_distinct )); then
      echo "FAIL  ${cfg} (${label}) -- explored ${distinct:-0} distinct states, below floor ${min_distinct}" >&2
      cat "${out}" >&2
      return 1
    fi
    if ! grep -q "Finished checking temporal properties" "${out}"; then
      echo "FAIL  ${cfg} (${label}) -- temporal properties were not checked" >&2
      cat "${out}" >&2
      return 1
    fi
    echo "PASS  ${cfg} (${label}) -- ${stats}"
    return 0
  fi
  echo "FAIL  ${cfg} (${label}) -- expected pass, got exit ${rc}" >&2
  cat "${out}" >&2
  return 1
}

expect_fail() {
  local cfg="$1"
  local expected_exit="$2"
  local expected_pattern="$3"
  local label="$4"
  local out="${WORK_DIR}/${cfg%.cfg}.out"
  local rc=0
  run_tlc "${cfg}" "${out}" || rc=$?
  if [[ "${rc}" -eq "${expected_exit}" ]] && grep -Fq "${expected_pattern}" "${out}" && grep -q "^State 2:" "${out}"; then
    echo "FAIL-AS-EXPECTED  ${cfg} (${label}) -- ${expected_pattern}"
    return 0
  fi
  echo "UNEXPECTED  ${cfg} (${label}) -- expected exit ${expected_exit} with '${expected_pattern}', got exit ${rc}" >&2
  cat "${out}" >&2
  return 1
}

expect_pass "ChatDelivery.cfg" 10000 "current origin/main: safety, liveness, backoff budget"
expect_pass "ChatDeliveryLiveStartTimeout.cfg" 500 "current origin/main: live-start timeout under persistent errors"
expect_fail "ChatDeliveryIssue181.cfg" 12 "Invariant OfflineTimeDoesNotSpendBudget is violated." "known open finding (#181)"
expect_fail "Past_288377fb_NoUnansweredReuse.cfg" 12 "Invariant NoDuplicateMessage is violated." "past mistake 288377fb~1 (001d39e7)"
expect_fail "Past_a66efdd5_FailOnStartDrop.cfg" 12 "Invariant SingleSessionNoGhost is violated." "past mistake a66efdd5~1 (ede8b0cd)"
expect_fail "Past_5b478328_UnboundedStartReconcile.cfg" 13 "Temporal properties were violated." "past mistake 5b478328~1 (83cd8243)"
expect_fail "Past_44ac58f7_NoStretchCancel.cfg" 12 "Invariant OfflineTimeDoesNotSpendBudget is violated." "past mistake 44ac58f7~1 (92451163)"

echo "All 7 model checks matched expectations."
