#!/usr/bin/env bash
# verify-clients.sh — human verification harness for Omnilook.
#
# Launches each client in turn; when the game window closes, prompts
# for pass/fail plus an optional note and appends the row to
# verification-results.md. A nonzero game/gradle exit pre-fills the
# prompt as FAIL (override allowed — a clean close after manual quit
# can also exit nonzero on some versions).
#
# Usage:
#   ./verify-clients.sh                 # dev clients, default env list
#   ./verify-clients.sh fabric mojmap   # dev clients, specific envs
#   ./verify-clients.sh --prod fabric lexforge13 ...
#                                       # prod smoke-test clients
#                                       # (-PsmokeLoader=<env> per env)
#
# Results are cumulative across runs — re-verify an env any time; the
# latest row wins when reading the table.
set -u
cd "$(dirname "$0")"

RESULTS=verification-results.md
MODE=dev
if [ "${1:-}" = "--prod" ]; then MODE=prod; shift; fi

if [ $# -gt 0 ]; then
    ENVS=("$@")
else
    ENVS=(intermediaryfabric fabric mojmap legacyfabric ornithe babric \
          rift liteloader nil bta reindev lexforge12 cleanroom lexforge13 lexforge16 \
          lexforge7 neoforge quilt foxloader)
fi

[ -f "$RESULTS" ] || printf '# Omnilook human verification results\n\n| env | mode | result | note |\n|---|---|---|---|\n' > "$RESULTS"

echo "== probing available tasks (one gradle invocation)..."
TASKLIST="$(./gradlew tasks --all --console=plain -q 2>/dev/null)"

pass=0; fail=0; skip=0
for env in "${ENVS[@]}"; do
    if [ "$MODE" = prod ]; then
        task="runSmokeTestProdClient"
        extra=(-PsmokeLoader="$env")
    else
        task="run$(echo "${env:0:1}" | tr '[:lower:]' '[:upper:]')${env:1}Client"
        extra=()
    fi

    # cheap existence probe: gradle errors fast on unknown tasks
    if ! echo "$TASKLIST" | grep -qE "^$task( |$)"; then
        echo "== $env: no task $task — skipping"
        skip=$((skip+1))
        continue
    fi

    echo
    echo "================================================================"
    echo "== $env ($MODE) — launching $task"
    echo "== check: freelook toggles on grave, camera moves, no glitches"
    echo "================================================================"
    ./gradlew "$task" "${extra[@]}" --console=plain
    rc=$?

    if [ $rc -ne 0 ]; then
        default="fail"
        echo "== $env exited abnormally (rc=$rc)"
    else
        default="pass"
    fi

    # prompt on the tty even if stdin is redirected
    printf '== %s [%s] pass/fail/skip? ' "$env" "$default" >/dev/tty
    read -r verdict </dev/tty
    verdict="${verdict:-$default}"
    case "$verdict" in
        p|pass) verdict=pass ;;
        f|fail) verdict=fail ;;
        s|skip) verdict=skip ;;
    esac
    note=""
    if [ "$verdict" = fail ]; then
        printf '== one-line note (what broke)? ' >/dev/tty
        read -r note </dev/tty
    fi

    printf '| %s | %s | %s | %s |\n' "$env" "$MODE" "$verdict" "${note//|/\\|}" >> "$RESULTS"
    echo "== recorded: $env $verdict"
    case "$verdict" in
        pass) pass=$((pass+1)) ;;
        fail) fail=$((fail+1)) ;;
        *) skip=$((skip+1)) ;;
    esac
done

echo
echo "== done: $pass passed, $fail failed, $skip skipped — results in $RESULTS"
