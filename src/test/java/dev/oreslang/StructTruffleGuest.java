package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Source;

/** Acceptance driver for the Truffle profile. No Java AOT or guest JIT credit. */
public final class StructTruffleGuest {
    private StructTruffleGuest() {}

    static long run(String source) {
        try (var context = Context.create(OresLanguage.ID)) {
            var guest = Source.newBuilder(OresLanguage.ID, source, "guest.atto").buildLiteral();
            return context.eval(guest).asLong();
        }
    }

    public static void main(String[] args) throws Exception {
        String source = Files.readString(Path.of(args[0]));
        try {
            OresCompiler.parseAndTypeCheckNumericProfile(source, true);
        } catch (IllegalArgumentException rejected) {
            System.err.println(rejected.getMessage());
            System.exit(1);
            return;
        }
        System.out.println(run(source));
    }
}
