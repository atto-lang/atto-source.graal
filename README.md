# atto-source.graal

**The Atto compiler and runtime built on Truffle and Graal.** It runs Atto programs with a Truffle interpreter that Graal optimizes while the program runs.

Its sibling, [atto-source.java](https://github.com/atto-lang/atto-source.java), compiles Atto programs directly instead, before they run. The two split from one repository on 2026-12-31.

## Goal: Native Image and JIT together

One executable that is compiled ahead of time with Native Image, starts fast, and still gets faster because Graal optimizes Atto programs as they run.

| Part | When it is compiled | Today |
| --- | --- | --- |
| Atto runtime and Truffle interpreter | Ahead of time, by Native Image | **Works.** The image builds, includes Graal's optimizer and runs Atto programs |
| Hot Atto code | While the program runs, by Graal's JIT | **Started.** Loops over numbers, bools and strings, and the plain functions they call, are compiled. Everything else is still interpreted |
| The Atto program itself, before it starts | Not compiled ahead of time by Truffle | Use [atto-source.java](https://github.com/atto-lang/atto-source.java) when you need this |

| | **atto-source.graal** (this repo) | [**atto-source.java**](https://github.com/atto-lang/atto-source.java) |
| --- | --- | --- |
| How a program runs | Truffle interprets it, then Graal optimizes hot code while it runs | Compiled to JVM classes before it runs |
| Output | A Native Image containing the Atto runtime and Graal's optimizer | A Native Image of your program, or a jar |
| Best for | Full language coverage and long-running programs that benefit from run-time optimization | Native Image: CLIs and Lambda functions. Jar: long-running servers |
| Works today | Everything the Java backend runs on `main` | Small numeric programs on `main`; HTTP servers on an open branch |
| Main gap | Graal optimizes only simple loops so far | Covers only part of the language |

**Use this repository** for the widest language support. **Use [atto-source.java](https://github.com/atto-lang/atto-source.java)** for small programs that must start fast, once it supports the features you need.

## Current limits

- **Graal optimizes only simple loops so far.** A loop qualifies when it and the functions it calls use only local numbers, bools and strings. Loops that contain another loop, an await, a method call, a field, a collection or a closure still run in the evaluator, which is ordinary Java code that Graal can't see through.
- **It is slower than the direct compiler.** On the same Spin server test, the JVM build handled about 13,400 requests a second and the direct compiler about 82,900. The target is 60,000.
- **The fix is a rewrite of the evaluator's hot paths as Truffle nodes.** That work happens here. The old evaluator keeps running everything not yet converted. Set `-Dores.scalarLoops=off` to run the converted loops in it too, for comparison.
- The Spin, CLI, NATS, Pingora and graph demos depend on pull requests that are not on `main` yet.


### Closed struct scope

`A::make{}` constructs a fieldless value directly. `A::make()` selects a constructor. Populated brace forms follow declaration order. In one source file use a grouped `with` block, `define constructor on A with (int x)`, `define constructor on A(int x)` or `constructor (A)(int x): self`. Methods may use `define mtd on A read():int`. Detached declarations may precede the owner.

This subset requires a zero-argument integer main, immutable nonescaping struct locals, scalar fields or earlier nominal products, straight-line initialization or a single conditional or delegation, and scalar-returning methods. Explicit Option arguments are literals. Specialization is bounded to int and bool, one owner parameter and up to two method parameters. No heap identity, cross-file access, arbitrary effects or general object ABI is provided. Use the [shared execution cases](https://github.com/atto-lang/atto-platform-conformance/tree/main/fixtures/virtual-construction-v1) for qualification.

## iPhone and Android

Not planned for this compiler. iPhone apps can't use a JIT, and Android apps don't run on a normal JVM. The plan is to use [atto-source.llvm](https://github.com/atto-lang/atto-source.llvm) for both. See the [phone plan](https://github.com/atto-lang/atto-platform.mobile/blob/main/docs/IPHONE_ANDROID_PLAN.md).

## Build and run

Use Oracle GraalVM 25.3.4.1. With an older GraalVM 25, Truffle fails its version check and falls back to an interpreter with no optimizer.

```sh
mvn -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
java --enable-native-access=ALL-UNNAMED \
  -cp "target/classes:$(cat target/classpath.txt)" \
  dev.oreslang.launcher.OresMain examples/together.ores
```

Native Image builds:

| Command | Output | Graal's optimizer |
| --- | --- | --- |
| `mvn -Pnative-hybrid -DskipTests package` | `target/ores-hybrid` | Included. This is the target build |
| `mvn -Pnative-aot -DskipTests package` | `target/ores-aot` | Left out. Interpreter only |

Run the tests with `mvn test`.

## Execution rules

These follow the [execution-mode decision of 2026-12-31](https://github.com/atto-lang/atto-spec/blob/main/decisions/2026-12-31-backend-execution-modes.md).

- Truffle on GraalVM is the way this backend runs Atto, on the JVM or in a Native Image. Guest code may be interpreted first and optimized while it runs.
- Reject programs that fail parsing, type or ownership checks before running guest code. Optimization must not change results, errors, application effects or cleanup.
- Report the mode of every run: JVM or Native Image, and optimizing or interpreter-only runtime.
- A Truffle run is not full guest AOT. Sealed images still forbid interpreters and JIT.
- Qualify guest and process zero-GC separately.

The parser, type and ownership checkers, actor runtime and standard library exist in both repositories and must stay identical for now. A change to shared code needs a matching pull request in the other repository.

**Dependency linkage and call dispatch are independent.** Static linkage includes a dependency in the image. Dynamic linkage binds an authenticated, ABI-compatible precompiled module before its initializers run. Either can use a fixed call target or select among admitted compiled targets at runtime. For example, a shared library can export one fixed function, and a static executable can use a vtable. Mixed linkage chooses per dependency. Sealed builds require static guest linkage but still permit closed dynamic dispatch. Neither choice authorizes runtime compilation or live rebinding. Only actors may upgrade under the separate generation protocol. See [package linkage](https://github.com/atto-lang/atto-spec/blob/main/language/package-linkage-profiles-v1.md).

## Naming and specification migration

This is the canonical AttoLang backend repository for Truffle on GraalVM. Use `.atto` for portable AttoLang source; do not use historical repository links or naming in new examples.

AttoLang (formerly Oreslang / ores-lang) uses `atto` as the canonical developer CLI and `attoc` as the compiler CLI where implemented. These are cross-backend naming targets, not a claim that this backend already installs both commands. Preserve verified historical executable, fixture and ABI identifiers until compatible replacements are independently tested. Record exact source head, actual executable names, supported help/version behavior, valid and invalid `.atto` inputs, and alias equivalence before certifying CLI parity.

- **Normative grammar and semantics:** [atto-spec](https://github.com/atto-lang/atto-spec). Check the current versioned contracts for ownership operations (`borrow!`, `take!`, `share!`, `copy!`, `copy!!`), implicit argument borrowing, `lt!` binders, `eq`/`neq` value equality, `susp` effects and file/module `define const`. These are *specification targets*, not claims of executable support in this backend.
- **Positive and negative guest execution evidence:** [atto-platform-conformance](https://github.com/atto-lang/atto-platform-conformance) and [atto-compilers-parity-testing](https://github.com/atto-lang/atto-compilers-parity-testing). Report `passed`, `failed`, `unsupported` or `not executed`, and pin exact compiler, source tree, target and toolchain.
- **Portable shared sources and target constraints:** [atto-common-source](https://github.com/atto-lang/atto-common-source) and [atto-target-profiles](https://github.com/atto-lang/atto-target-profiles). Keep backend-specific gaps explicit, and do not infer guest parity from host tests or zero-step CI runs.

## Ecosystem

- [AttoLang language organization](https://github.com/atto-lang)
- [Atto commercial infrastructure](https://github.com/atto-co)

## Repository ownership and contribution routing

**Belongs here:** The Truffle evaluator and its nodes, Graal optimization, Native Images that include the optimizing runtime, Java host-library import admission, actor-owned heap/stack runtime and guest execution tests.

**Belongs elsewhere:** Direct compilation of Atto to JVM classes lives in atto-source.java. Normative semantics live in atto-spec; portable .atto library source belongs in atto-common-source; LLVM/.NET/Rust/Wasm implementations must remain in their own backend repos.

**Security and portability boundary:** Host Java/Graal library calls require explicit capabilities, ownership and lifetime fencing. Native Image compilation or Epsilon host smoke alone is not proof of zero GC, isolation or guest-level parity.

AttoLang is the canonical project identity. Use `.atto` source, `atto-*` package and repository names, and the active AttoLang CLI contract for current documentation. Do not duplicate normative semantics from [atto-spec](https://github.com/atto-lang/atto-spec).

**Evidence gate:** record exact compiler/runtime head and tree, target/toolchain, nonzero executed steps, positive and negative guest results, and explicit passed/failed/unsupported/not-executed states. Host-only CI and `steps=[]` do not establish guest support. README scope is not a feature-completeness claim.

## Zero-GC execution options

See [zero-GC options and qualification gates](docs/ZERO_GC_OPTIONS.md) for host versus guest collection, AOT, large external regions and evidence requirements (TARGET / NOT_EXECUTED).

<!-- shared-stdlib:begin -->
## Shared core, alloc and std source

Portable library code for this compiler is maintained once in
[atto-lang/atto-common-source/stdlib](https://github.com/atto-lang/atto-common-source/tree/main/stdlib)
and shared by every `atto-source.*` compiler. The target is that 50–80% of this
repository's `core`, `alloc` and `std` code comes from there
([plan](https://github.com/atto-lang/atto-common-source/blob/main/docs/STDLIB_SHARING_PLAN_V1.md)).

* **Write new portable library code in atto-common-source, not here.** That covers
  algorithms, data structures, policies, codecs and checked arithmetic written in Atto.
  This repository keeps only compiler-specific code: compiler primitive bindings,
  runtime adapters, backend-only exports (an `extension`) and workarounds for a
  language feature this compiler lacks (a `variant_reason` naming the feature).
* **Files listed in [`vendor/atto-stdlib/lock.json`](vendor/atto-stdlib/lock.json) are
  pinned copies.** Fix them in atto-common-source, then update the pin. CI rejects
  local edits to them.
* Before adding a library file, check whether atto-common-source already has it.
  Never copy a library file from another compiler. Move it to atto-common-source instead.

```sh
T=../atto-common-source/tools/atto-stdlib/Cargo.toml
cargo run -q --manifest-path "$T" -- --compiler . sync --upstream ../atto-common-source --revision <common-commit>
cargo run -q --manifest-path "$T" -- --compiler . check --upstream ../atto-common-source
cargo run -q --manifest-path "$T" -- --compiler . ratio --list 20   # shared fraction and largest local files
```

Programs can import every file in the lock by its name in atto-common-source, for example
`import module dag from "atto.core/dag";` or `import module tcp_policy from "atto.core/net/tcp_policy";`.
Two names have an older module of this compiler too. `std.assert` and `atto.std/assert` give the shared module,
and `std/assert` the older one. The same holds for `compute`.
For extensions, variants and the lock format, see
[shared core, alloc and std source](https://github.com/atto-lang/atto-common-source/blob/main/docs/SHARED_STDLIB.md).
<!-- shared-stdlib:end -->

## Compiler threads

`--pthreads=N` sets how many threads the compiler itself may use, from 1 to 256. The default is 4. It can stand anywhere before a `--`. The output is the same for every N, and a bad count stops with `E_PTHREADS` and exit status 2. It does not change how many threads the compiled program uses.

It limits Native Image (`--parallelism=N`) in `build --list-native`. The other steps do their work on one thread, apart from the JVM's own threads. `--threads` is a different option: the threads of the program that runs.
