#!/usr/bin/env bash
# Run from the repository root. See tests/fixtures/reactive/README.md.
set -euo pipefail
cd "$(dirname "$0")/.."
fixtures=tests/fixtures/reactive
test "$(git hash-object "$fixtures/reactive-diamond.atto")" = 49ebddb9a32213fb1ab97f638bb8308d449335bb
printf 'head=%s tree=%s\n' "$(git rev-parse HEAD)" "$(git rev-parse 'HEAD^{tree}')"
git diff --exit-code HEAD -- "$fixtures" scripts/reactive-guests.sh
mkdir -p target
work=$(mktemp -d "$PWD/target/reactive.XXXXXXXX")
trap 'rm -rf "$work"' EXIT

case "${1:?expected jvm, aot or hybrid}" in
    jvm)
        cp_run="target/classes:$(cat target/shared-stdlib-classpath)"
        launcher=(java --enable-native-access=ALL-UNNAMED -cp "$cp_run")
        cli=dev.oreslang.launcher.OresMain
        ;;
    aot|hybrid) test -x "target/ores-$1" ;;
    *) exit 2 ;;
esac

probe() {
    local mode=$1 status=0
    shift
    "$@" "$fixtures/$guest.atto" >"$work/log" 2>&1 || status=$?
    cat "$work/log"
    printf '%s %s exit=%d\n' "$guest" "$mode" "$status"
    if [[ $guest == reactive-diamond && $status == 1 ]] &&
            grep -Eiq 'Signal|Computed|[Pp]arse error|unexpected token|expected .* (at|line) ' "$work/log"; then
        echo "reactive-diamond $mode NOT_VERIFIED guest rejected or failed"
        return
    fi
    test "$status" -eq 42
    if [[ $mode == jvm-jit ]]; then
        # JIT permission and successful guest execution do not prove compilation.
        if ! grep -E 'opt done.*ores-eval' "$work/log"; then
            echo "$guest optimizing compilation NOT_VERIFIED"
        fi
    fi
}

for guest in scalar-control reactive-diamond; do
    case "$1" in
        jvm)
            probe jvm-interpreter "${launcher[@]}" -Dtruffle.UseFallbackRuntime=true "$cli" --mode=aot
            probe jvm-jit "${launcher[@]}" -Dpolyglot.engine.TraceCompilation=true "$cli" --mode=jit
            ;;
        aot|hybrid) probe "native-$1" "target/ores-$1" "--mode=$1" --platform=linux ;;
    esac
done
