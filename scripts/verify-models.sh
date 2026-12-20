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
  if [[ -n "${INSPECT_CLASSES:-}" ]]; then
    if ! parsed="$("${JAVA_BIN}" -XX:+TieredCompilation -XX:TieredStopAtLevel=1 -cp "${INSPECT_CLASSES}:${JAR_PATH}" InspectCfg "${cfg_path}" 2>&1)"; then
      echo "FAIL  ${cfg_name} -- TLC ModelConfig parse failed: ${parsed}" >&2
      return 1
    fi
  else
    if ! parsed="$("${JAVA_BIN}" -cp "${JAR_PATH}" "${INSPECT_CFG}" "${cfg_path}" 2>&1)"; then
      echo "FAIL  ${cfg_name} -- TLC ModelConfig parse failed: ${parsed}" >&2
      return 1
    fi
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
  local sub_rc=0 sub_err=""
  sub_err="$(MODEL_DIR="${WORK_DIR}" expect_pass "selftest-missing-inv.cfg" 1 "${ALL_INVS}" "${ALL_PROPS}" "self-test" 1 "fast" 2>&1)" || sub_rc=$?
  if (( sub_rc == 0 )) || ! printf '%s\n' "${sub_err}" | grep -Fq "INVARIANTS mismatch:"; then
    echo "FAIL  self-test (removed invariant under expect_pass) -- rc=${sub_rc} err=${sub_err}" >&2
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
    AllowOverlappingDurableSend = FALSE
    AllowConcurrentOrdinary = FALSE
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
    NoLookupDraftLost
    StaleBackoffIsCancellable

PROPERTIES
    EventualDeliveryOrRetry
    OfflineTimeDoesNotSpendBudget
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

  local shadow_cwd="${WORK_DIR}/shadow-cwd"
  local shadow_target_dir="${WORK_DIR}/shadow-target"
  mkdir -p "${shadow_cwd}" "${shadow_target_dir}"
  printf 'SPECIFICATION Spec\nINVARIANTS\n    %s\nPROPERTIES\n    %s\n' \
    "${ALL_INVS}" "${ALL_PROPS}" > "${shadow_cwd}/selftest-shadow.cfg"
  printf 'SPECIFICATION Spec\nINVARIANTS\n    %s\nPROPERTIES\n    %s\n' \
    "${expected_without_nodup}" "${ALL_PROPS}" > "${shadow_target_dir}/selftest-shadow.cfg"
  if err="$(cd "${shadow_cwd}" && assert_cfg_checks "${shadow_target_dir}/selftest-shadow.cfg" "${ALL_INVS}" "${ALL_PROPS}" 2>&1)"; then
    echo "FAIL  self-test (same-basename shadow fixture) -- preflight read shadow config from working directory instead of target" >&2
    return 1
  fi
  if ! printf '%s\n' "${err}" | grep -Fq "INVARIANTS mismatch:" || ! printf '%s\n' "${err}" | grep -Fq "got '${expected_without_nodup}'"; then
    echo "FAIL  self-test (same-basename shadow fixture) -- unexpected preflight error: ${err}" >&2
    return 1
  fi
  echo "SELF-TEST PASS  same-basename shadow fixture rejected (${err})"
}

resolve_abs_path() {
  local p="$1"
  if [[ "${p}" = /* ]]; then
    echo "${p}"
  else
    echo "$(cd "$(dirname "${p}")" && pwd)/$(basename "${p}")"
  fi
}

JAVA_BIN="$(resolve_abs_path "$(find_java)")"
JAVAC_BIN="$(dirname "${JAVA_BIN}")/javac"
ensure_jar
JAR_PATH="$(resolve_abs_path "${JAR_PATH}")"

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "${WORK_DIR}"' EXIT
if [[ -n "${LOG_DIR}" ]]; then
  mkdir -p "${LOG_DIR}"
fi

INSPECT_CLASSES=""
if [[ -x "${JAVAC_BIN}" ]]; then
  INSPECT_CLASSES="${WORK_DIR}/inspect"
  mkdir -p "${INSPECT_CLASSES}"
  "${JAVAC_BIN}" -cp "${JAR_PATH}" -d "${INSPECT_CLASSES}" "${INSPECT_CFG}"
fi

detect_cpus() {
  if command -v nproc >/dev/null 2>&1; then
    nproc
  elif command -v getconf >/dev/null 2>&1; then
    getconf _NPROCESSORS_ONLN
  else
    echo 2
  fi
}

CPUS="$(detect_cpus)"
TLC_SMALL_JOBS="${TLC_SMALL_JOBS:-$(( CPUS > 4 ? 4 : CPUS ))}"
if (( TLC_SMALL_JOBS < 1 )); then TLC_SMALL_JOBS=1; fi

run_tlc() {
  local cfg="$1"
  local out_file="$2"
  local workers="$3"
  local lncheck_mode="$4"
  local tier="${5:-full}"
  local meta_dir="${WORK_DIR}/meta-${cfg%.cfg}"
  mkdir -p "${meta_dir}"
  local jvm_flags=(-XX:+UseParallelGC)
  if [[ "${tier}" == "fast" ]]; then
    jvm_flags=(-XX:+UseSerialGC -XX:+TieredCompilation -XX:TieredStopAtLevel=1 -Xmx384m)
  fi
  local extra_flags=(-checkpoint 0)
  if [[ "${lncheck_mode}" == "final" ]]; then
    extra_flags+=(-lncheck final)
  fi
  set +e
  "${JAVA_BIN}" "-Djava.io.tmpdir=${meta_dir}" "${jvm_flags[@]}" -cp "${JAR_PATH}" tlc2.TLC \
    -deadlock -workers "${workers}" "${extra_flags[@]}" -metadir "${meta_dir}" \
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
  local workers="${6:-auto}"
  local tier="${7:-full}"
  assert_cfg_checks "${MODEL_DIR}/${cfg}" "${req_invs}" "${req_props}" || return 1
  local out="${WORK_DIR}/${cfg%.cfg}.out"
  local rc=0
  run_tlc "${cfg}" "${out}" "${workers}" "final" "${tier}" || rc=$?
  if [[ "${rc}" -eq 0 ]] && grep -q "Model checking completed. No error has been found." "${out}"; then
    local stats distinct
    stats="$(grep -E '^[0-9]+ states generated, [0-9]+ distinct states found' "${out}" | tail -n 1 || true)"
    distinct="$(printf '%s\n' "${stats}" | sed -nE 's/^[0-9]+ states generated, ([0-9]+) distinct states found.*/\1/p')"
    if [[ -z "${distinct}" ]] || (( distinct < min_distinct )); then
      echo "FAIL  ${cfg} (${label}) -- explored ${distinct:-0} distinct states, below floor ${min_distinct}" >&2
      cat "${out}" >&2
      return 1
    fi
    if [[ " ${req_props} " == *" EventualDeliveryOrRetry "* ]] && ! grep -q "Finished checking temporal properties" "${out}"; then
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
  local label="$6"
  local workers="${7:-1}"
  local tier="${8:-fast}"
  assert_cfg_checks "${MODEL_DIR}/${cfg}" "${req_invs}" "${req_props}" || return 1
  local out="${WORK_DIR}/${cfg%.cfg}.out"
  local rc=0
  run_tlc "${cfg}" "${out}" "${workers}" "default" "${tier}" || rc=$?
  if [[ "${rc}" -ne "${expected_exit}" ]] || ! grep -Fq "${expected_pattern}" "${out}"; then
    echo "UNEXPECTED  ${cfg} (${label}) -- expected exit ${expected_exit} with '${expected_pattern}', got exit ${rc}" >&2
    cat "${out}" >&2
    return 1
  fi
  echo "FAIL-AS-EXPECTED  ${cfg} (${label}) -- ${expected_pattern}"
}

ALL_INVS="TypeOK NoDuplicateMessage SingleSessionNoGhost DeliveredMeansDaemonHasIt FreshIdForNewLogicalSend NoLookupDraftLost StaleBackoffIsCancellable"
ALL_PROPS="EventualDeliveryOrRetry OfflineTimeDoesNotSpendBudget"
OVERLAP_PROPS="EventualDeliveryOrRetry OfflineTimeDoesNotSpendBudget NoStaleIdReuseAfterOverlappingDurable"
CONCURRENT_PROPS="EventualDeliveryOrRetry OfflineTimeDoesNotSpendBudget NoStaleIdReuseAfterOverlappingOrdinary NoStaleIdReuseAfterOverlappingDurable RestoredDraftRetryReusesOriginalId NoBExcludedFromReuse NoBStaleReuseAfterDelivery"
POST_ADD_PROPS="EventualDeliveryOrRetry OfflineTimeDoesNotSpendBudget NoInfinitePostAddBackoffLoop NoInfiniteResumeBackoffLoop"

run_preflight_self_tests

# Run the four large multi-worker checks with full CPU parallelism each (no cross-JVM contention).
LARGE_WORKERS="${TLC_WORKERS:-auto}"
expect_pass "ChatDelivery.cfg" 10000 "${ALL_INVS}" "${ALL_PROPS}" "current origin/main: shared-session ordinary + first-turn safety, liveness, budget" "${LARGE_WORKERS}" "full"
expect_pass "ChatDeliveryCrossSession.cfg" 10000 "${ALL_INVS}" "${ALL_PROPS}" "current origin/main: cross-session and shared-session (OrdSessionMode=any) slice" "${LARGE_WORKERS}" "full"
expect_pass "ChatDeliveryOverlappingSendReuse.cfg" 10000 "${ALL_INVS}" "${OVERLAP_PROPS}" "overlapping durable and ordinary sends: all invariants, liveness, budget, no stale id reuse" "${LARGE_WORKERS}" "full"
expect_pass "ChatDeliveryConcurrentOrdinary.cfg" 50000 "${ALL_INVS}" "${CONCURRENT_PROPS}" "concurrent ordinary sends with distinct claims and restored-draft retry identity" "${LARGE_WORKERS}" "full"

# Run the 16 small (<10k-state) checks concurrently in bounded slots using C1-only JVMs,
# then emit results in deterministic order.
SMALL_PIDS=()
SMALL_NAMES=()
wait_small_slot() {
  while (( ${#SMALL_PIDS[@]} >= TLC_SMALL_JOBS )); do
    local next_pids=()
    local p
    for p in "${SMALL_PIDS[@]}"; do
      if kill -0 "${p}" 2>/dev/null; then
        next_pids+=("${p}")
      fi
    done
    SMALL_PIDS=("${next_pids[@]+"${next_pids[@]}"}")
    if (( ${#SMALL_PIDS[@]} >= TLC_SMALL_JOBS )); then
      sleep 0.1
    fi
  done
}

launch_small() {
  local id="$1"
  shift
  SMALL_NAMES+=("${id}")
  if (( TLC_SMALL_JOBS <= 1 )); then
    local rc=0
    "$@" >"${WORK_DIR}/res-${id}.out" 2>"${WORK_DIR}/res-${id}.err" || rc=$?
    echo "${rc}" >"${WORK_DIR}/res-${id}.rc"
    return 0
  fi
  wait_small_slot
  (
    rc=0
    "$@" >"${WORK_DIR}/res-${id}.out" 2>"${WORK_DIR}/res-${id}.err" || rc=$?
    echo "${rc}" >"${WORK_DIR}/res-${id}.rc"
  ) &
  SMALL_PIDS+=($!)
}

launch_small "01" expect_pass "ChatDeliveryOrdinary.cfg" 100 "${ALL_INVS}" "${ALL_PROPS}" "current origin/main: standalone existing-session ordinary sends" 1 "fast"
launch_small "02" expect_pass "ChatDeliveryLiveStartTimeout.cfg" 500 "${ALL_INVS}" "${ALL_PROPS}" "current origin/main: live-start timeout under persistent errors" 1 "fast"
launch_small "03" expect_pass "ChatDeliveryIssue181.cfg" 1000 "${ALL_INVS}" "${ALL_PROPS}" "fixed #181: refresh body block and cancel lag never debit offline time" 1 "fast"
launch_small "04" expect_pass "ChatDeliveryPostAddReconcileLoop.cfg" 1000 "${ALL_INVS}" "${POST_ADD_PROPS}" "fixed post-add reconcile: bounded connected timeout and Retry path under persistent errors" 1 "fast"

launch_small "05" expect_fail "Past_PostAddReconcileLoop.cfg" 13 "Temporal properties were violated." "" "NoInfinitePostAddBackoffLoop" "past mistake (pre-D2): unbounded post-add reconciliation loop"
launch_small "06" expect_fail "Past_Issue181_OfflineDebit.cfg" 13 "Action property PollDebitWithinConnectedStretch is violated." "" "PollDebitWithinConnectedStretch" "past mistake #181: wall-clock debit charges offline time after stretch end"
launch_small "07" expect_fail "Past_288377fb_NoUnansweredReuse.cfg" 12 "Invariant NoDistinctWireIdDuplicateOnRetry is violated." "NoDistinctWireIdDuplicateOnRetry" "" "past mistake 288377fb~1 (001d39e7)"
launch_small "08" expect_fail "Past_8690eb3b_DurableKeepsUnanswered.cfg" 13 "Action property NoReuseOfUnclearedUnansweredAfterDurable is violated." "" "NoReuseOfUnclearedUnansweredAfterDurable" "past mistake 8690eb3b~1 (2ce8f31f)"
launch_small "09" expect_fail "Past_a66efdd5_FailOnStartDrop.cfg" 13 "Action property NoFailOnLostInitWithDaemonSession is violated." "" "NoFailOnLostInitWithDaemonSession" "past mistake a66efdd5~1 (ede8b0cd)"
launch_small "10" expect_fail "Past_5b478328_UnboundedStartReconcile.cfg" 13 "Temporal properties were violated." "" "NoInfiniteResumeBackoffLoop" "past mistake 5b478328~1 (83cd8243)"
launch_small "11" expect_fail "Past_44ac58f7_NoStretchCancel.cfg" 12 "Invariant StaleBackoffIsCancellable is violated." "StaleBackoffIsCancellable" "" "past mistake 44ac58f7~1 (92451163)"
launch_small "12" expect_fail "Past_Review2_FingerprintFallback.cfg" 12 "Invariant FreshIdForNewLogicalSend is violated." "FreshIdForNewLogicalSend" "" "review-2 item 1: payload fingerprint reuse fallback after abandoning restored draft"
launch_small "13" expect_fail "Past_Review2_SharedLookupSlot.cfg" 12 "Invariant NoLookupDraftLost is violated." "NoLookupDraftLost" "" "review-2 item 3: shared lookup slot discards B's pending lookup when A retries"
launch_small "14" expect_fail "Past_Review2_BExcluded.cfg" 13 "Action property NoBExcludedFromReuse is violated." "" "NoBExcludedFromReuse" "review-2 item 4: B excluded from restored-draft retry identity"
launch_small "15" expect_fail "Past_Review3_BPostDeliveryReuse.cfg" 13 "Action property NoBStaleReuseAfterDelivery is violated." "" "NoBStaleReuseAfterDelivery" "review-3 item 4: stale id reuse on B same-payload send after delivery"
launch_small "16" expect_fail "Past_Review3_MergeRestoredDrafts.cfg" 13 "Action property RestoredDraftRetryReusesOriginalId is violated." "" "RestoredDraftRetryReusesOriginalId" "review-3 item 1: merging two restored drafts drops retry identity"
launch_small "17" expect_fail "Past_Review2_PreSendDropsRetry.cfg" 12 "Invariant NoDistinctWireIdDuplicateOnRetry is violated." "NoDistinctWireIdDuplicateOnRetry" "" "pre-send NotConnectedException dropping prior RetryAttempt on 2-fault retry"

wait
failed=0
for id in "${SMALL_NAMES[@]}"; do
  [[ -s "${WORK_DIR}/res-${id}.out" ]] && cat "${WORK_DIR}/res-${id}.out"
  [[ -s "${WORK_DIR}/res-${id}.err" ]] && cat "${WORK_DIR}/res-${id}.err" >&2
  rc="$(cat "${WORK_DIR}/res-${id}.rc" 2>/dev/null || echo 1)"
  if (( rc != 0 )); then failed=1; fi
done
if (( failed != 0 )); then
  exit 1
fi

echo "All 21 model checks and 3 preflight self-tests matched expectations."
