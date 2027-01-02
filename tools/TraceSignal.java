import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import org.graalvm.polyglot.Source;
import java.nio.file.Files;
import java.nio.file.Path;

/** Test-only compilation tracing in a restricted developer context. */
public final class TraceSignal {
    public static void main(String[] args) throws Exception {
        var source = Source.newBuilder("ores", Files.readString(Path.of(args[0])), "diamond.atto").build();
        try (var context = IsolatePolicy.developer()
                .restrictedContextBuilder(ExecutionProfile.parse("jit", "server"))
                .err(System.err)
                .logHandler(System.err)
                .allowExperimentalOptions(true)
                .option("engine.TraceCompilation", "true")
                .option("engine.CompileImmediately", "true")
                .option("engine.BackgroundCompilation", "false")
                .build()) {
            int result = context.eval(source).asInt();
            if (result != 42) throw new AssertionError(result);
            System.out.println("Truffle diamond returned " + result);
        }
    }
}
