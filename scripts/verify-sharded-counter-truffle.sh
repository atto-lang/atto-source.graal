#!/usr/bin/env bash
# Exercise the real JVM launcher. Keep Truffle root compilation separate from
# host JIT compilation of Java methods behind OresEvalRootNode.executeBoundary.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
: "${JAVA_HOME:?Set JAVA_HOME to a JVMCI-enabled LabsJDK matching the compiler pin}"
java="$JAVA_HOME/bin/java"
version=$(sed -n 's/.*<graalvm.version>\([^<]*\)<\/graalvm.version>.*/\1/p' pom.xml)
[[ -x "$java" && "$version" =~ ^[0-9]+(\.[0-9]+)+$ ]] || exit 69
command -v timeout >/dev/null || { echo 'GNU timeout is required' >&2; exit 69; }
classpath_file=target/counter-truffle-classpath.txt
if [[ ! -f target/classes/dev/oreslang/launcher/OresMain.class || ! -s "$classpath_file" ]]; then
    echo 'Build the counter test classpath first (docs/sharded-counter.md).' >&2
    exit 69
fi
classpath="target/classes:$(cat "$classpath_file")"
[[ "$classpath:" == *"/truffle-runtime-$version.jar:"* ]] || {
    echo "Rebuild target classpath for pinned Truffle version $version" >&2
    exit 69
}
repo="${MAVEN_REPO_LOCAL:-$HOME/.m2/repository}/org/graalvm"
upgrade=
for component in compiler/compiler compiler/options sdk/collections truffle/truffle-compiler sdk/word; do
    jar="$repo/$component/$version/${component##*/}-$version.jar"
    [[ -f "$jar" ]] || { echo "Missing pinned JVMCI component $jar" >&2; exit 69; }
    upgrade="${upgrade:+$upgrade:}$jar"
done

work=$(mktemp -d "${TMPDIR:-/tmp}/counter-truffle.XXXXXX")
trap 'rm -rf "$work"' EXIT
# Ambient launcher flags could silently select a different engine or turn
# off the JVMCI version checks. Use only the options declared here.
unset JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS _JAVA_OPTIONS
jvm=("$java" -XX:+UnlockExperimentalVMOptions -XX:+EnableJVMCI --upgrade-module-path "$upgrade"
     --enable-native-access=ALL-UNNAMED -Dores.runtime.carriers=native
     -Dpolyglot.engine.AllowExperimentalOptions=true -Dpolyglot.engine.TraceCompilation=true
     -Dpolyglot.engine.BackgroundCompilation=false -Dpolyglot.engine.MultiTier=false)
launcher=(-cp "$classpath" dev.oreslang.launcher.OresMain)
root_trace='^\[engine\] opt done[[:space:]].* OresEvalRootNode(@[[:xdigit:]]+)?[[:space:]]+[|]Tier 2[|]'
run() {
    local mode=$1
    shift
    if ! timeout 180 "${jvm[@]}" "$@" "${launcher[@]}" "$guest" >"$work/$mode.out" 2>"$work/$mode.err" ||
       grep -Eiq 'fallback runtime|version check failed|opt fail' "$work/$mode.err" ||
       ! cmp "$work/expected" "$work/$mode.out"; then
        echo "$guest failed in $mode mode" >&2
        tail -n 20 "$work/$mode.err" >&2
        exit 1
    fi
}

"$java" -version
fixtures=('' _growth _resize _u64 _unsigned)
if [[ $# == 1 && $1 == --host-jit ]]; then
    fixtures=(_resize)
elif [[ $# != 0 ]]; then
    echo "usage: $0 [--host-jit]" >&2
    exit 64
fi
for suffix in "${fixtures[@]}"; do
    guest="tests/atto_libraries/std_sharded_counter$suffix.atto"
    # These five fixtures use unescaped numeric output and separators.
    expected=$(sed -n 's@^// expect-stdout-json: "\([0-9.|]*\)"$@\1@p' "$guest")
    [[ -n "$expected" ]] || { echo "Missing stdout expectation in $guest" >&2; exit 1; }
    printf '%s' "$expected" >"$work/expected"
    if [[ $# == 1 ]]; then
        # A focused second probe for the atomic Java host method. Compile only
        # addLong with the pinned JVMCI compiler to isolate its log entry.
        run host -Dpolyglot.engine.Compilation=false -XX:+UseJVMCICompiler \
            -XX:-UseJVMCINativeLibrary -XX:-TieredCompilation -Xbatch \
            -XX:CompileThreshold=500 -XX:CompileCommand=quiet \
            -XX:CompileCommand=compileonly,dev.oreslang.runtime.ShardedCounter::addLong \
            "-Xlog:jit+compilation=debug:file=$work/host.log"
        if ! grep -Em1 'jit,compilation\].* b +dev\.oreslang\.runtime\.ShardedCounter::addLong \([0-9]+ bytes\)$' "$work/host.log"; then
            echo "Missing JVMCI compilation of ShardedCounter.addLong" >&2
            exit 1
        fi
        printf 'COUNTER_HOST_JIT_PASS|pin=%s|guest=%s|stdout=%s\n' "$version" "$guest" "$expected"
        continue
    fi
    run interpreter -Dpolyglot.engine.Compilation=false
    if grep -q '^\[engine\] opt done' "$work/interpreter.err"; then
        echo "Unexpected Truffle compilation for $guest in interpreter mode" >&2
        exit 1
    fi
    run optimizing -Dpolyglot.engine.Compilation=true -Dpolyglot.engine.CompileImmediately=true
    if ! grep -Em1 "$root_trace" "$work/optimizing.err"; then
        echo "No Tier 2 OresEvalRootNode compilation for $guest" >&2
        tail -n 20 "$work/optimizing.err" >&2
        exit 1
    fi
    printf 'COUNTER_TRUFFLE_PASS|pin=%s|guest=%s|tier=2|stdout=%s\n' "$version" "$guest" "$expected"
done
