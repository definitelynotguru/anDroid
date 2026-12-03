#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODEL_DIR="${ROOT_DIR}/models"
SPEC_FILE="${MODEL_DIR}/ChatDelivery.tla"
INSPECT_CFG="${ROOT_DIR}/scripts/InspectCfg.java"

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

normalize_list() {
  local raw="$1"
  if [[ -z "${raw}" ]]; then
    return 0
  fi
  printf '%s\n' "${raw}" | tr ' ' '\n' | sed '/^$/d' | LC_ALL=C sort -u | paste -sd ' ' -
}

assert_cfg_checks() {
  local cfg_path="$1"
  local req_invs="$2"
  local req_props="$3"
  local cfg_name
  cfg_name="$(basename "${cfg_path}")"
  local parsed
  if ! parsed="$("${JAVA_BIN}" -cp "${JAR_PATH}" "${INSPECT_CFG}" "${cfg_path}" 2>&1)"; then
    echo "FAIL  ${cfg_name} -- TLC ModelConfig parse failed: ${parsed}" >&2
    return 1
  fi
  local inv_line prop_line
  inv_line="$(printf '%s\n' "${parsed}" | grep -E '^CFG_INVARIANTS=' | tail -n 1 || true)"
  prop_line="$(printf '%s\n' "${parsed}" | grep -E '^CFG_PROPERTIES=' | tail -n 1 || true)"
  if [[ -z "${inv_line}" || -z "${prop_line}" ]]; then
    echo "FAIL  ${cfg_name} -- TLC ModelConfig output missing required fields" >&2
    return 1
  fi
  local actual_invs actual_props expected_invs expected_props
  actual_invs="${inv_line#CFG_INVARIANTS=}"
  actual_props="${prop_line#CFG_PROPERTIES=}"
  expected_invs="$(normalize_list "${req_invs}")"
  expected_props="$(normalize_list "${req_props}")"
  if [[ "${actual_invs}" != "${expected_invs}" ]]; then
    echo "FAIL  ${cfg_name} -- INVARIANTS mismatch: expected '${expected_invs}', got '${actual_invs}'" >&2
    return 1
  fi
  if [[ "${actual_props}" != "${expected_props}" ]]; then
    echo "FAIL  ${cfg_name} -- PROPERTIES mismatch: expected '${expected_props}', got '${actual_props}'" >&2
    return 1
  fi
}

run_preflight_self_tests() {
  local expected_without_nodup
  expected_without_nodup="$(normalize_list "${ALL_INVS/NoDuplicateMessage/}")"

  local missing_cfg="${WORK_DIR}/selftest-missing-inv.cfg"
  printf 'SPECIFICATION Spec\nINVARIANTS\n    %s\nPROPERTIES\n    %s\n' \
    "${expected_without_nodup}" "${ALL_PROPS}" > "${missing_cfg}"
  local err=""
  if err="$(assert_cfg_checks "${missing_cfg}" "${ALL_INVS}" "${ALL_PROPS}" 2>&1)"; then
    echo "FAIL  self-test (removed invariant) -- preflight unexpectedly accepted missing NoDuplicateMessage" >&2
    return 1
  fi
  if ! printf '%s\n' "${err}" | grep -Fq "INVARIANTS mismatch:" || ! printf '%s\n' "${err}" | grep -Fq "got '${expected_without_nodup}'"; then
    echo "FAIL  self-test (removed invariant) -- unexpected preflight error: ${err}" >&2
    return 1
  fi
  echo "SELF-TEST PASS  removed-invariant fixture rejected (${err})"

  local quoted_cfg="${WORK_DIR}/selftest-quoted-comment.cfg"
  cat > "${quoted_cfg}" <<'CFG'
SPECIFICATION Spec

CONSTANTS
    BugMode = "\\*" (*
INVARIANTS
    NoDuplicateMessage
*)
    EnableOrdinary = TRUE
    EnableFirstTurn = TRUE
    OrdSessionMode = "shared"
    StartFromPersistedRefused = FALSE
    AllowRefreshBodyBlock = FALSE
    AllowCancelLagTicks = FALSE
    PersistentLoadErrors = "none"
    MaxFaults = 2
    StartCheckBudget = 2
    MaxTransientErrors = 1

INVARIANTS
    TypeOK
    SingleSessionNoGhost
    DeliveredMeansDaemonHasIt
    FreshIdForNewLogicalSend
    OfflineTimeDoesNotSpendBudget

PROPERTIES
    EventualDeliveryOrRetry
CFG
  if err="$(assert_cfg_checks "${quoted_cfg}" "${ALL_INVS}" "${ALL_PROPS}" 2>&1)"; then
    echo "FAIL  self-test (quoted-comment fixture) -- preflight unexpectedly counted commented-out NoDuplicateMessage" >&2
    return 1
  fi
  if ! printf '%s\n' "${err}" | grep -Fq "INVARIANTS mismatch:" || ! printf '%s\n' "${err}" | grep -Fq "got '${expected_without_nodup}'"; then
    echo "FAIL  self-test (quoted-comment fixture) -- unexpected preflight error: ${err}" >&2
    return 1
  fi
  echo "SELF-TEST PASS  quoted-comment fixture rejected (${err})"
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
  local req_invs="$3"
  local req_props="$4"
  local label="$5"
  assert_cfg_checks "${MODEL_DIR}/${cfg}" "${req_invs}" "${req_props}"
  local out="${WORK_DIR}/${cfg%.cfg}.out"
  local rc=0
  run_tlc "${cfg}" "${out}" || rc=$?
  if [[ "${rc}" -eq 0 ]] && grep -q "Model checking completed. No error has been found." "${out}"; then
    local stats distinct
    stats="$(grep -E '^[0-9]+ states generated, [0-9]+ distinct states found' "${out}" | tail -n 1 || true)"
    distinct="$(printf '%s\n' "${stats}" | sed -nE 's/^[0-9]+ states generated, ([0-9]+) distinct states found.*/\1/p')"
    if [[ -z "${distinct}" ]] || (( distinct < min_distinct )); then
      echo "FAIL  ${cfg} (${label}) -- explored ${distinct:-0} distinct states, below floor ${min_distinct}" >&2
      cat "${out}" >&2
      return 1
    fi
    if [[ -n "${req_props}" ]] && ! grep -q "Finished checking temporal properties" "${out}"; then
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
  local req_invs="$4"
  local req_props="$5"
  local trace_patterns="$6"
  local label="$7"
  if [[ -z "${trace_patterns}" ]]; then
    echo "FAIL  ${cfg} (${label}) -- expect_fail requires non-empty trace patterns" >&2
    return 1
  fi
  assert_cfg_checks "${MODEL_DIR}/${cfg}" "${req_invs}" "${req_props}"
  local out="${WORK_DIR}/${cfg%.cfg}.out"
  local trace="${WORK_DIR}/${cfg%.cfg}.trace"
  local rc=0
  run_tlc "${cfg}" "${out}" || rc=$?
  if [[ "${rc}" -ne "${expected_exit}" ]] || ! grep -Fq "${expected_pattern}" "${out}"; then
    echo "UNEXPECTED  ${cfg} (${label}) -- expected exit ${expected_exit} with '${expected_pattern}', got exit ${rc}" >&2
    cat "${out}" >&2
    return 1
  fi
  awk '/^Error: The (behavior up to this point is|following behavior constitutes a counter-example):/{show=1} show && /^[0-9]+ states generated/{exit} show{print}' "${out}" > "${trace}"
  if ! grep -q "^State 2:" "${trace}"; then
    echo "UNEXPECTED  ${cfg} (${label}) -- missing multi-step counterexample trace" >&2
    cat "${out}" >&2
    return 1
  fi
  local -a pats=()
  IFS='|' read -r -a pats <<< "${trace_patterns}"
  local pat
  for pat in "${pats[@]}"; do
    if [[ -n "${pat}" ]] && ! grep -Fq "${pat}" "${trace}"; then
      echo "UNEXPECTED  ${cfg} (${label}) -- counterexample trace missing required pattern '${pat}'" >&2
      cat "${out}" >&2
      return 1
    fi
  done
  echo "FAIL-AS-EXPECTED  ${cfg} (${label}) -- ${expected_pattern}"
}

ALL_INVS="TypeOK NoDuplicateMessage SingleSessionNoGhost DeliveredMeansDaemonHasIt FreshIdForNewLogicalSend OfflineTimeDoesNotSpendBudget"
NON_BUDGET_INVS="TypeOK NoDuplicateMessage SingleSessionNoGhost DeliveredMeansDaemonHasIt FreshIdForNewLogicalSend"
ALL_PROPS="EventualDeliveryOrRetry"

run_preflight_self_tests

expect_pass "ChatDelivery.cfg" 10000 "${ALL_INVS}" "${ALL_PROPS}" "current origin/main: shared-session ordinary + first-turn safety, liveness, budget"
expect_pass "ChatDeliveryCrossSession.cfg" 10000 "${ALL_INVS}" "${ALL_PROPS}" "current origin/main: cross-session and shared-session (OrdSessionMode=any) slice"
expect_pass "ChatDeliveryOrdinary.cfg" 100 "${ALL_INVS}" "${ALL_PROPS}" "current origin/main: standalone existing-session ordinary sends"
expect_pass "ChatDeliveryLiveStartTimeout.cfg" 500 "${ALL_INVS}" "${ALL_PROPS}" "current origin/main: live-start timeout under persistent errors"
expect_pass "ChatDeliveryIssue181Companion.cfg" 1000 "${NON_BUDGET_INVS}" "${ALL_PROPS}" "companion pass on #181 config: safety and liveness"
expect_pass "ChatDeliveryPostAddReconcileLoopCompanion.cfg" 1000 "${ALL_INVS}" "" "companion pass on post-add reconcile config: all invariants"
expect_pass "ChatDeliveryAsyncPollDebitCompanion.cfg" 1000 "${NON_BUDGET_INVS}" "${ALL_PROPS}" "companion pass on async poll debit config: safety and liveness"

expect_fail "ChatDeliveryIssue181.cfg" 12 "Invariant OfflineTimeDoesNotSpendBudget is violated." "OfflineTimeDoesNotSpendBudget" "" "<PollRefreshHeadersArrived |<SocketDrop |<PollObserveDrop |<PollRefreshBodyDone |<PollDebit " "known open finding (#181)"
expect_fail "ChatDeliveryPostAddReconcileLoop.cfg" 13 "Temporal properties were violated." "" "EventualDeliveryOrRetry" "<FirstTurnDeliverFinish |ftResume = FALSE|<PollCheckTransientError |<PollBackoffDone |Back to state " "open finding: unbounded post-add reconciliation loop"
expect_fail "ChatDeliveryAsyncPollDebit.cfg" 12 "Invariant OfflineTimeDoesNotSpendBudget is violated." "OfflineTimeDoesNotSpendBudget" "" "<SocketDrop |<PollObserveDrop |<PollWorkerExit |<PollDebit " "open finding: async poll cancel-to-debit offline budget charge"

expect_fail "Past_288377fb_NoUnansweredReuse.cfg" 12 "Invariant NoDuplicateMessage is violated." "NoDuplicateMessage" "" "<OrdinaryPost |<OrdinaryPostFinish |<DaemonHandleOrdinarySend |ordAttempts = 2" "past mistake 288377fb~1 (001d39e7)"
expect_fail "Past_8690eb3b_DurableKeepsUnanswered.cfg" 12 "Invariant FreshIdForNewLogicalSend is violated." "FreshIdForNewLogicalSend" "" '<OrdinaryPostFinish |<FirstTurnRetryRefused |<FirstTurnDeliverFinish |ftPhase = "Delivered"|ordLogical = 2' "past mistake 8690eb3b~1 (2ce8f31f)"
expect_fail "Past_a66efdd5_FailOnStartDrop.cfg" 12 "Invariant SingleSessionNoGhost is violated." "SingleSessionNoGhost" "" '<DaemonHandleInit |<FirstTurnStartFinish |ftPhase = "Failed"' "past mistake a66efdd5~1 (ede8b0cd)"
expect_fail "Past_5b478328_UnboundedStartReconcile.cfg" 13 "Temporal properties were violated." "" "EventualDeliveryOrRetry" "<FirstTurnStartFinish |ftResume = TRUE|<PollCheckTransientError |<PollBackoffDone |Back to state " "past mistake 5b478328~1 (83cd8243)"
expect_fail "Past_44ac58f7_NoStretchCancel.cfg" 12 "Invariant OfflineTimeDoesNotSpendBudget is violated." "OfflineTimeDoesNotSpendBudget" "" "<PollCheckTransientError |<SocketDrop |<PollBackoffDone |<PollDebit " "past mistake 44ac58f7~1 (92451163)"

echo "All 15 model checks and 2 preflight self-tests matched expectations."
