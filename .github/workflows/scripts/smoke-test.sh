#!/usr/bin/env bash
# Boots a real Paper or Folia server with the built plugin jar and checks it
# actually loads and enables, not just compiles. One invocation covers one
# (server_type, mc_version): the server jar is downloaded once, then booted
# once per mode in PLAN_MODES on a fresh instance (plugins/, worlds and
# configs wiped; Paperclip's patched cache/libraries/versions reused):
#   none - AnarchyPhantoms alone (the soft dependency is absent)
#   plan - AnarchyPhantoms + Plan Player Analytics, asserting PlanHook
#          registered its DataExtension and set up its tables in Plan's DB
# Every mode runs even if an earlier one failed; the exit status is the
# first failure's.
#
# Required env: SERVER_TYPE (paper|folia), TARGET_MC_VERSION, JAR_PATH
# Optional env: TARGET_CHANNEL  Fill build channel (default STABLE; pinned
#                               versions like Paper 1.21.9 pass ALPHA)
#               PLAN_MODES      default "none plan"
#               PLAN_JAR_URL    Plan download URL; resolved via
#                               resolve-plan-jar-url.sh when empty
#               GH_TOKEN, UA    passed through to that lookup / Fill
#               SMOKE_LOG_DIR   where each mode's logs are copied
#                               (default $RUNNER_TEMP/smoke-logs)
set -uo pipefail

: "${SERVER_TYPE:?must be paper or folia}"
: "${TARGET_MC_VERSION:?must be set}"
: "${JAR_PATH:?path to the built plugin jar}"
export UA="${UA:-anarchy-phantoms-ci/1.0}"
TARGET_CHANNEL="${TARGET_CHANNEL:-STABLE}"
PLAN_MODES="${PLAN_MODES:-none plan}"
PLAN_JAR_URL="${PLAN_JAR_URL:-}"
RUNNER_TEMP="${RUNNER_TEMP:-${TMPDIR:-/tmp}}"
GITHUB_STEP_SUMMARY="${GITHUB_STEP_SUMMARY:-/dev/null}"
SMOKE_LOG_DIR="${SMOKE_LOG_DIR:-$RUNNER_TEMP/smoke-logs}"
SERVER_DIR="$RUNNER_TEMP/smoketest"
PLAN_JAR="$RUNNER_TEMP/Plan.jar"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PLUGIN_NAME="AnarchyPhantoms"
# PlanHook's log lines marking the end of its async storage setup.
PLAN_STORAGE_READY="Phantom stats are being logged to Plan's"
PLAN_STORAGE_FAILED="Plan event storage setup failed"

case "$SERVER_TYPE" in
  paper|folia) ;;
  *) echo "::error::SERVER_TYPE must be 'paper' or 'folia', got '$SERVER_TYPE'"; exit 1 ;;
esac
for mode in $PLAN_MODES; do
  case "$mode" in
    none|plan) ;;
    *) echo "::error::PLAN_MODES entries must be 'none' or 'plan', got '$mode'"; exit 1 ;;
  esac
done
if [ ! -f "$JAR_PATH" ]; then
  echo "::error::Jar not found at $JAR_PATH"
  exit 1
fi
JAR_PATH="$(cd "$(dirname "$JAR_PATH")" && pwd)/$(basename "$JAR_PATH")"

fetch() { curl -sSfL --retry 3 --retry-delay 5 --retry-all-errors -H "User-Agent: $UA" "$@"; }

# --- One-time downloads ------------------------------------------------------

download_server() {
  echo "::group::Downloading $TARGET_CHANNEL $SERVER_TYPE $TARGET_MC_VERSION"
  rm -rf "$SERVER_DIR"
  mkdir -p "$SERVER_DIR"
  # Exact version only: generate-matrix.sh already confirmed a build exists
  # on this channel. If Fill changed since, fail loudly rather than test a
  # different version than the job name says.
  local url
  url=$(fetch "https://fill.papermc.io/v3/projects/$SERVER_TYPE/versions/$TARGET_MC_VERSION/builds" \
    | jq -r --arg ch "$TARGET_CHANNEL" 'map(select(.channel == $ch)) | .[0].downloads."server:default".url // empty')
  if [ -z "$url" ]; then
    echo "::error::No $TARGET_CHANNEL $SERVER_TYPE build found for $TARGET_MC_VERSION"
    echo "::endgroup::"
    return 1
  fi
  echo "Downloading: $url"
  fetch -o "$SERVER_DIR/server.jar" "$url" || { echo "::error::Server download failed"; echo "::endgroup::"; return 1; }
  echo "::endgroup::"
}

download_plan() {
  echo "::group::Downloading Plan Player Analytics"
  if [ -z "$PLAN_JAR_URL" ]; then
    PLAN_JAR_URL=$(bash "$SCRIPT_DIR/resolve-plan-jar-url.sh") || { echo "::endgroup::"; return 1; }
  fi
  echo "Downloading: $PLAN_JAR_URL"
  fetch -o "$PLAN_JAR" "$PLAN_JAR_URL" || { echo "::error::Could not download Plan from $PLAN_JAR_URL"; echo "::endgroup::"; return 1; }
  echo "::endgroup::"
}

# --- Per-mode instance -------------------------------------------------------

# Wipes everything from the previous boot except server.jar and Paperclip's
# patched output, then lays down a fresh instance for $1 (none|plan).
reset_instance() {
  local mode="$1"
  find "$SERVER_DIR" -mindepth 1 -maxdepth 1 \
    ! -name server.jar ! -name cache ! -name libraries ! -name versions \
    -exec rm -rf {} +
  mkdir -p "$SERVER_DIR/plugins" "$SERVER_DIR/logs"
  cp "$JAR_PATH" "$SERVER_DIR/plugins/"

  if [ "$mode" = "plan" ]; then
    cp "$PLAN_JAR" "$SERVER_DIR/plugins/Plan.jar"
    # Plan won't finish enabling unless the GeoLite2 EULA is accepted, and
    # it only writes its config on first boot, so pre-seed it. Everything
    # else stays at Plan's defaults (SQLite, local webserver), and
    # geolocation stays on so this setting is actually exercised.
    mkdir -p "$SERVER_DIR/plugins/Plan"
    printf 'Data_gathering:\n  Accept_GeoLite2_EULA: true\n' > "$SERVER_DIR/plugins/Plan/config.yml"
  fi

  echo "eula=true" > "$SERVER_DIR/eula.txt"
  # Cheapest possible boot: offline, a single-layer void world (world-gen
  # was what used to blow the timeout on shared runners), no structures or
  # mobs, minimal view distance.
  cat > "$SERVER_DIR/server.properties" <<'EOF'
online-mode=false
server-port=25599
level-type=minecraft:flat
generator-settings={"layers":[{"block":"minecraft:air","height":1}],"biome":"minecraft:the_void"}
generate-structures=false
spawn-npcs=false
spawn-monsters=false
spawn-protection=0
view-distance=3
simulation-distance=3
EOF
  : > "$SERVER_DIR/console.log"
  : > "$SERVER_DIR/logs/latest.log"
}

# Boots the server once and stops it as soon as it reports "Done" (or a
# plugin error). Output is streamed live to the job log via tee.
#
# All detection reads console.log (raw JVM stdout via tee), NOT
# logs/latest.log: log4j2's RollingRandomAccessFile appender flushes on its
# own schedule, so under CI contention "Done" can be on the console long
# before it reaches disk - polling the file produced false stall failures.
boot_server() {
  local mode="$1"
  (
    cd "$SERVER_DIR" || exit 1
    # 600s watch window: healthy void-world boots occasionally take far
    # longer than the usual ~10s on a contended runner. The outer timeout
    # adds 30s so a "Done" found at the edge still gets a clean stop.
    (
      for _ in $(seq 1 600); do
        if grep -qE '^\[[0-9:]+ INFO\]: Done \(|\*\*\*.*could not be loaded|Error occurred while enabling|disabled due to' console.log 2>/dev/null; then
          # PlanHook sets up its tables on an async thread after enable
          # (Plan may still be migrating its own DB on a fresh install):
          # give it up to 90s to report either way before stopping.
          if [ "$mode" = "plan" ]; then
            for _ in $(seq 1 90); do
              grep -qE "$PLAN_STORAGE_READY|$PLAN_STORAGE_FAILED" console.log 2>/dev/null && break
              sleep 1
            done
          fi
          sleep 2
          echo "stop"
          break
        fi
        sleep 1
      done
    ) | timeout 630 java -Xmx4G -Xms2G \
          -XX:ActiveProcessorCount=4 \
          -XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=200 \
          -jar server.jar --nogui 2>&1 | tee console.log
  ) || true
}

# Returns 0 on pass, 2 for a pure slow/stalled boot (worth one retry),
# 1 for anything concrete (retrying won't fix a real bug).
verdict() {
  local mode="$1" log="$SERVER_DIR/console.log" failed=0 stall_only=1

  if [ ! -s "$log" ]; then
    echo "::error::Server produced no console output at all - it likely failed to start."
    return 1
  fi
  if grep -qiE "java\.lang\.OutOfMemoryError|A fatal error has been detected by the Java Runtime Environment|Could not reserve enough space" "$log"; then
    echo "::error::The JVM crashed or ran out of heap before the server finished starting (not a plugin error)."
    failed=1; stall_only=0
  fi
  if grep -qE "Error occurred while enabling $PLUGIN_NAME|Could not load '.*$(basename "$JAR_PATH")'|$PLUGIN_NAME.*disabled due to" "$log"; then
    echo "::error::$PLUGIN_NAME failed to enable. See the extracted error in the job summary."
    failed=1; stall_only=0
  fi
  if ! grep -qE "\[$PLUGIN_NAME\] Enabling $PLUGIN_NAME" "$log"; then
    echo "::error::Never saw '[$PLUGIN_NAME] Enabling $PLUGIN_NAME' - the server did not load the plugin."
    failed=1; stall_only=0
  fi
  if ! grep -qE '^\[[0-9:]+ INFO\]: Done \(' "$log"; then
    if grep -q "$PLUGIN_NAME" "$log"; then
      echo "::error::Server never reached 'Done' although $PLUGIN_NAME logged output - looks like a slow/stalled boot (world-gen, GC, CI contention), not a plugin crash."
    else
      echo "::error::Server never reached 'Done' and never mentioned $PLUGIN_NAME - it did not finish starting, independent of the plugin."
      stall_only=0
    fi
    failed=1
  fi

  # Plan mode must prove the integration engaged, from concrete log lines,
  # not merely the absence of errors.
  if [ "$mode" = "plan" ]; then
    if grep -qE "Error occurred while enabling Plan|Plan.*disabled due to" "$log"; then
      echo "::error::Plan Player Analytics itself failed to enable."
      failed=1; stall_only=0
    elif ! grep -qE "\[Plan\] Enabling Plan" "$log"; then
      echo "::error::Never saw '[Plan] Enabling Plan' - Plan was not loaded, so PlanHook was not exercised."
      failed=1; stall_only=0
    fi
    if ! grep -qE "Registered AnarchyPhantoms stats with Plan Player Analytics" "$log"; then
      echo "::error::PlanHook never registered its DataExtension with Plan."
      failed=1; stall_only=0
    fi
    if grep -qE "$PLAN_STORAGE_FAILED" "$log"; then
      echo "::error::$PLUGIN_NAME could not set up its tables in Plan's database. See the stack trace in the log."
      failed=1; stall_only=0
    elif ! grep -qE "$PLAN_STORAGE_READY" "$log"; then
      echo "::error::$PLUGIN_NAME never confirmed its Plan event storage was ready (no '$PLAN_STORAGE_READY' within 90s)."
      failed=1
    fi
  fi

  if [ "$failed" -ne 0 ]; then
    {
      echo "### ❌ $SERVER_TYPE $TARGET_MC_VERSION, plan=$mode"
      echo '```'
      relevant=$(awk '/\[AnarchyPhantoms\]|\[Plan\]|Error occurred while enabling|Caused by:|\tat /' "$log" | tail -n 100)
      if [ -n "$relevant" ]; then printf '%s\n' "$relevant"; else tail -n 100 "$log"; fi
      echo '```'
    } >> "$GITHUB_STEP_SUMMARY"
    [ "$stall_only" -eq 1 ] && return 2
    return 1
  fi
  echo "### ✅ $SERVER_TYPE $TARGET_MC_VERSION, plan=$mode" >> "$GITHUB_STEP_SUMMARY"
}

run_mode() {
  local mode="$1" attempt status=0
  for attempt in 1 2; do
    echo "::group::Boot $attempt/2: $SERVER_TYPE $TARGET_MC_VERSION, plan=$mode"
    reset_instance "$mode"
    boot_server "$mode"
    echo "::endgroup::"
    verdict "$mode"
    status=$?
    mkdir -p "$SMOKE_LOG_DIR/$mode"
    cp "$SERVER_DIR/console.log" "$SERVER_DIR/logs/latest.log" "$SMOKE_LOG_DIR/$mode/" 2>/dev/null || true
    if [ "$status" -eq 2 ] && [ "$attempt" -eq 1 ]; then
      echo "::warning::plan=$mode looked like a CI stall (never reached 'Done', no concrete plugin error). Retrying once."
      continue
    fi
    break
  done
  return "$status"
}

download_server || exit 1
case " $PLAN_MODES " in *" plan "*) download_plan || exit 1 ;; esac

EXIT=0
for mode in $PLAN_MODES; do
  run_mode "$mode"
  status=$?
  [ "$EXIT" -eq 0 ] && EXIT=$status
done
exit "$EXIT"
