# Dense FP64 array compilation for Java

This opt-in driver uses the checked Rust frontend and emits direct Java
methods for a closed numeric program with `pub fnc main(): int`. JDK 21
compiles those methods to class files ahead of execution. The JAR has
no Atto parser, interpreter, guest compiler or Truffle dependency. The
general Java CLI and existing bounded FP64 compiler are unchanged.

## Build and use

Use the exact sibling revisions in `.github/workflows/dense-java-aot.yml`.
From the atto-source.java repository, with Rust, Node.js and JDK 21
installed, run the following commands with a fresh destination directory.

```sh
out="$(mktemp -d)"
bash array-aot/build.sh ../atto-source.rs "$out/atto-java-array"
"$out/atto-java-array" sample.atto -o "$out/Guest0.java"
javac --release 21 -proc:none -d "$out" array-aot/Frame.java "$out/Guest0.java"
```

Each output filename supplies a unique numeric class suffix. A static
host in the same package, `dev.oreslang.fp64.dense`, calls the generated
class directly. For example, the following allocates the host storage once.

```java
byte[] storage = new byte[1 << 20];
Frame frame = new Frame(storage, 0, storage.length);
long[] result = new long[1];
int status = Guest0.run(frame, storage.length, result);
```

The host lends a frame exclusively during one call. The frame clears
the permitted prefix at entry. Guest memory consists of offsets into
the selected byte slice. Storage is reusable when execution returns.
Use independent frames and disjoint slices for concurrent calls.
Only status zero writes the result. The allowed budget is 0 through
1048576 bytes, also bounded by the available slice.

| Status | Meaning |
| --- | --- |
| 0 | Successful return |
| 1 | Checked integer overflow |
| 3 | Invalid host arguments or exhausted guest storage |
| 8 | Invalid shift count |
| 10 | Array bounds failure |

The status interface is specific to this profile. It does not implement
general Atto error propagation. Unsupported checked operations and
recursive call graphs fail compilation. Ordinary JVM class-file limits
also apply. The source file alone is insufficient execution evidence.

## Verify

```sh
bash array-aot/test.sh ../atto-source.rs ../atto-tensor ../atto-autograd
```

The test harness sends identical guest source to the Wasm and Java
emitters. The upstream tensor and tape tests validate Wasm against their
numerical oracles, including deliberately incorrect variants. A separately
compiled static host compares every Java result with the corresponding
checked Wasm result. It also tests oversized indices, growth, byte limits,
invalid host arguments, cleanup between calls and unchanged result slots
on failure. The same JAR runs with `-Xint` and normal JVM settings, limited
to `java.base`. These are JVM class execution tests. Native Image and
process-wide zero-GC behavior require separate qualification.
