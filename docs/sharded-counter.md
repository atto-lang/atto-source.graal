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
