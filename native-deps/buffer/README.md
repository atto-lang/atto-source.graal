# Truffle native buffer guest

This Linux preview lowers a single checked Bytes to Bytes call to a Truffle
RootNode. Only the immutable plan is retained. The call target receives
the current host grant. The actual process boundary is outside partial
evaluation. Use the matching BufferPlan and BufferHost sources from
atto-source.java/native-deps/buffer. The direct emitter is unnecessary.

Set cp to an absolute classpath containing truffle-api and its dependencies
at the version pinned in pom.xml. Use a private build directory and a
trusted JDK. See atto-package.rs for the required operator lock.

```sh
javac -proc:none -cp "$cp" -d classes "$shared/BufferPlan.java" \
  "$shared/BufferHost.java" "$src/TruffleBuffer.java"
java -Dtruffle.UseFallbackRuntime=true -cp "classes:$cp" atto.buffer.TruffleBuffer \
  regular reverse reverse_blocking "$digest" "$source" \
  regular reverse reverse_blocking "$digest" "$manager" "$manifest" \
  "$helper" "$store" "$lock" 3 < input.bin
```

The first five arguments authorize lowering. The next ten are the same
trusted runtime arguments as for the direct guest. Use absolute paths,
bounded input, a private working directory and one process per invocation.
The JVM fallback test prints its Truffle runtime and call target on stderr
after execution. Only result bytes go to stdout. This exercises an isolated
Truffle guest entry. It does not qualify the main interpreter, optimizing
JIT, Native Image or the inherited Java archive adapter. Exclude from tenants.
