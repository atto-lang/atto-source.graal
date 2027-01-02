# Linux native sessions on Graal

## Truffle interpreter

The regular host compiles archive/ArchiveRoot.java against truffle-api
and the three SDK dependencies plus polyglot. The independent Truffle
path accepts a trusted digest and the exact plan from the shared LLVM
checker, then the nine runtime arguments below. The compiler host must
keep this plan immutable. Guest code never supplies command arguments.
Run the class atto.archive.ArchiveRoot in a fresh private directory.
The conformance harness builds and invokes the class directly.

The root validates the full sequence before spawning a worker. It creates
one Truffle node per operation, retains scalar results in invocation-local
slots and owns one statement generation at a time. No handle leaves the
session. Recoverable call failures close child before parent. A broken
stream is discarded. Cleanup never retries a consumed close. A 15-second
budget covers input and the worker exchange. Results are published only
after a clean EOF and successful worker exit. A timeout cannot roll back
an already committed append. The manager and helper must be trusted.
Never expose this entry in a tenant.

Set ATTO_SESSION_GRAAL to this checkout and ATTO_TRUFFLE_CP to the pinned
absolute classpath from atto-platform-conformance/native-buffer-v1.
Run native-session-v1/check.mjs as described there with the shared checker.
The reported mode is JVM interpreter only. No optimizing JIT, Native Image
or whole-compiler coverage is implied.

## Inherited Java adapter (separate compatibility check)

This opt-in Java backend emits a Java class from a checked archive session
plan. The trusted host sets ATTO_SESSION_CHECKER to the absolute executable
path built from atto-source.llvm/native-deps/session-check.cpp. Only that
build-time checker reads Atto syntax. The emitter embeds the operation
sequence and image digest. The compiled guest rechecks the runtime grant
before loading the C session launcher using the Foreign Function & Memory API.
Binary standard input remains available to the launcher.

Use a Linux JDK with the jdk.compiler module, a C compiler and trusted build
paths. JDK 21 uses preview FFM. JDK 22 and newer provide the final API.
Run from this checkout with absolute paths and a trusted SHA-256.

```sh
export ATTO_SESSION_CHECKER="$LLVM/session-check"
sh driver --native-session-v1 regular archive_store session_blocking "$digest" "$source" > Guest.java
sh native-deps/link.sh Guest.java "$out" "$LLVM"
```

The output and its adjacent .session directory must be fresh paths. Keep
them together under a trusted host. Invoke the generated executable in a
private working directory with the same nine arguments as the LLVM guest.
Keep the JDK, JVM environment, library, checker and grant under host control.
No tenant may access this path. The guest executes on the JVM with a scoped
FFM arena. It is separate from the main Maven CLI and has no Native Image
certification.

Use a built archive_store.so and pinned helper from the ABI checkout,
plus an atto-package binary supporting serve-bytes. Test with

```sh
sh native-deps/check.sh "$LLVM" "$ABI" "$MANAGER"
```

This runs tenant and mismatched grant denial checks plus a real SQLite/zstd
worker with deferred child cleanup for binary and empty inputs.
