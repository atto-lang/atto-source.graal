#!/usr/bin/env bash
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
mvn -B -ntp -q test-compile dependency:build-classpath -Dmdep.outputFile="$dir/classpath"
classes="target/classes:target/test-classes:$(cat "$dir/classpath")"
run() {
    java --enable-native-access=ALL-UNNAMED -cp "$classes" "$@"
}
main=dev.oreslang.launcher.OresMain
cases=(ci/list-aot/cases/{LC01,LC02,LC03,LC04,LC05,LC06,LC07,flags,filter,empty_flags,pairs,shadow,nested,inferred,ownership,moved_empty,reversed}.atto ci/list-aot/LC30.atto ci/list-aot/LC31.atto)
run dev.oreslang.parser.ListComprehensionParserV1Test
run dev.oreslang.compiler.StrictListBuildEntryTest ci/list-aot
run dev.oreslang.compiler.StrictListBuildRuntimeTest ci/list-aot
run dev.oreslang.nodes.ListGuestFrameTest "${cases[@]}"
run dev.oreslang.nodes.ListGuestRootTest "${cases[@]}"
for src in "${cases[@]}"; do
    code=0
    run "$main" run --list-truffle "$src" 2>"$dir/cli.err" || code=$?
    if grep -Eq '(^oreslang:|Exception in thread|^Error:)' "$dir/cli.err"; then
        cat "$dir/cli.err" >&2
        exit 1
    fi
    expected=42
    if [[ $src == */reversed.atto ]]; then expected=1; fi
    test "$code" -eq "$expected"
done
for pair in LC11:E_LIST_GUARD LC12:E_LIST_ITERABLE LC13:E_LIST_PROJECTION LC14:E_LIST_COMPREHENSION_MIXED LC15:E_LIST_USE_AFTER_MOVE; do
    if run "$main" run --list-truffle "ci/list-aot/cases/${pair%:*}.atto" 2>"$dir/err"; then exit 1; fi
    grep -F "${pair#*:}" "$dir/err"
done
if run "$main" build ci/list-aot/cases/pairs.atto "$dir/guest" 2>"$dir/err"; then exit 1; fi
grep -F -- '--list-truffle' "$dir/err"
test ! -e "$dir/guest"
reject() {
    if run "$main" run --list-truffle "$1" 2>"$dir/err"; then exit 1; fi
    grep -F "$2" "$dir/err"
}
reject ci/list-aot/LC29.atto E_LIST_EMPTY_SOURCE
reject ci/list-aot/LC16.atto E_LIST_BORROW_ESCAPE
reject ci/list-aot/LC32.atto E_BANG_KEYWORD_WHITESPACE
ln -s "$PWD/ci/list-aot/cases/pairs.atto" "$dir/link.atto"
reject "$dir/link.atto" non-symlink
truncate -s 131073 "$dir/large.atto"
reject "$dir/large.atto" 'source exceeds bounded profile'
if run "$main" build --list-native ci/list-aot/LC29.atto "$dir/guest" 2>"$dir/err"; then exit 1; fi
grep -F E_LIST_EMPTY_SOURCE "$dir/err"
test ! -e "$dir/guest"
