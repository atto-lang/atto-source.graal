package dev.oreslang;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.frame.VirtualFrame;
import dev.oreslang.compiler.StructPlanRoot;
import java.nio.file.Files;
import java.nio.file.Path;
import org.graalvm.polyglot.Context;
import org.graalvm.nativeimage.ImageInfo;

/** Fails closed on fallback runtimes. No expected values are linked in. */
public final class StructTierSuite extends StructPlanRoot {
    private StructTierSuite(String source) { super(source); }
    private record Observation(long value, boolean compiled) {}

    @Override public Object execute(VirtualFrame frame) {
        if ((boolean) frame.getArguments()[0]) CompilerDirectives.transferToInterpreterAndInvalidate();
        long value = (long) super.execute(frame);
        return new Observation(value, CompilerDirectives.inCompiledCode());
    }

    private long check(boolean invalidate) {
        var target = getCallTarget();
        var first = (Observation) target.call(false);
        if (first.compiled) throw new AssertionError("no interpreter observation");
        for (int pass = 0; pass < (invalidate ? 2 : 1); pass++) {
            boolean compiled = false;
            // Unbound roots can use an engine with asynchronous compilation
            // and a higher threshold than the embedding context. Bound both
            // elapsed time and work, and let the compiler thread make progress.
            long started = System.nanoTime();
            for (int i = 0; !compiled && i < 8_388_608; i++) {
                if ((i & 2047) == 2047) {
                    if (System.nanoTime() - started > 10_000_000_000L) break;
                    java.util.concurrent.locks.LockSupport.parkNanos(500_000L);
                }
                var next = (Observation) target.call(false);
                if (next.value != first.value) throw new AssertionError("tier mismatch");
                compiled = next.compiled;
            }
            if (!compiled) throw new AssertionError("no guest compilation, pass " + pass);
            if (invalidate && pass == 0) {
                var back = (Observation) target.call(true);
                if (back.compiled || back.value != first.value) throw new AssertionError("deoptimization");
            }
        }
        return first.value;
    }

    public static void main(String[] args) throws Exception {
        boolean image = ImageInfo.inImageRuntimeCode();
        if (!args[0].equals(image ? "hybrid" : "jit")) throw new IllegalArgumentException("wrong runtime");
        System.err.println(Truffle.getRuntime().getName() + " in image " + image);
        try (var context = Context.newBuilder().allowExperimentalOptions(true)
                .option("engine.BackgroundCompilation", "false")
                .option("engine.MultiTier", "false")
                .option("engine.SingleTierCompilationThreshold", "8").build()) {
            context.enter();
            try {
                int count = Integer.parseInt(args[2]);
                boolean invalidate = true;
                for (int i = 0; i < count; i++) {
                    String source = Files.readString(Path.of(args[1], i + ".atto"));
                    StructTierSuite root;
                    try {
                        root = new StructTierSuite(source);
                    } catch (IllegalArgumentException e) {
                        if (e.getMessage() == null || !e.getMessage().matches("E_[A-Z_]+:.*")) throw e;
                        System.out.println(i + " " + e.getMessage().split(":", 2)[0]);
                        continue;
                    }
                    System.out.println(i + " " + root.check(invalidate));
                    invalidate = false;
                }
                if (invalidate) throw new AssertionError("no positive guest");
            } finally {
                context.leave();
            }
        }
    }
}
