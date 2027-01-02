# Truffle execution of shared sharded counters

The [shared Atto contract](https://github.com/atto-lang/atto-common-source/blob/117434497c7410db6d7dd420029e76ea0de691b3/docs/SHARDED_COUNTER.md)
owns construction policy, wrapping arithmetic and reduction. Truffle runs
the pinned `atto.std/sharded_counter` and `atto.core/counter_math` modules.
The [growth example](../tests/atto_libraries/std_sharded_counter_growth.atto)
prints `7|7|18|8`. The [unsigned example](../tests/atto_libraries/std_sharded_counter_u64.atto)
shows typed deltas and reduction modulo 2^64.

The no-argument constructor follows the native or locality carrier pool on
the executing worker. Outside these pools it starts with the available
processor count capped at 4096 and selects by thread ID. Workers can share
a cell. An explicit resize fixes the active width and leaves all previously
allocated cells readable. Concurrent reads can combine observations from
different instants. Await writers for the final total.

Construction and counter operations require `SHARED_MEMORY`. CPU tasks
can capture a shared handle. Actor mailbox transport is rejected.

Run the guest and routing tests with

```sh
mvn -Dores.runtime.carriers=native -Dtest=AttoLibrariesV1Test,ShardedCounterGuestTest,ShardedCounterCarrierTest test
```

The standalone JVM and Native Image compilation path lives in
[atto-source.java](https://github.com/atto-lang/atto-source.java).

## Verify Truffle optimization on the JVM

A matching LabsJDK can load the pinned Graal compiler modules from the local
Maven repository. This also works on a machine without a matching Oracle
GraalVM distribution. Use a JVMCI-enabled LabsJDK (tested with
`25.0.4.1+1-jvmci-25.3-b22`), Maven and GNU `timeout`. Set `JAVA_HOME` and
put its `bin` directory first on `PATH`. From the repository root, run

```sh
pin=$(sed -n 's/.*<graalvm.version>\([^<]*\)<\/graalvm.version>.*/\1/p' pom.xml)
mvn dependency:get -Dartifact=org.graalvm.compiler:compiler:"$pin"
mvn -DskipTests compile dependency:build-classpath -Dmdep.includeScope=runtime \
    -Dmdep.outputFile=target/counter-truffle-classpath.txt
scripts/verify-sharded-counter-truffle.sh
scripts/verify-sharded-counter-truffle.sh --host-jit
```

If Maven uses a custom local repository, set `MAVEN_REPO_LOCAL` to that
directory. The script leaves JVMCI version checks enabled.

The first command running the verifier launches the five positive counter
fixtures twice each with native carriers. It checks exact output against
each fixture in both modes. One process disables Truffle compilation, and
the other requests immediate synchronous compilation and must report a
completed Tier 2 compilation of `OresEvalRootNode`. A trace of a polyglot
wrapper alone fails this check.

The evaluator enters `executeBoundary` through `@TruffleBoundary`. The
root trace therefore establishes compilation of the entry point only.
The separate `--host-jit` probe runs the resize fixture with Truffle
compilation disabled and JVMCI compiling only the host method
`ShardedCounter.addLong`. It requires a compilation log entry for that
method and the expected output. These probes exercise different compiler
boundaries. Neither measures steady-state throughput or establishes
whole-program compilation.
