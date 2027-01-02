package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import java.nio.file.Files;
import java.nio.file.Path;

/** Batch driver for the standard Truffle language entry and hosted checker. */
public final class StructExecutionSuite {
    private StructExecutionSuite() {}

    public static void main(String[] args) throws Exception {
        if (!args[0].equals("truffle")) throw new IllegalArgumentException(args[0]);
        int count = Integer.parseInt(args[2]);
        for (int i = 0; i < count; i++) {
            String source = Files.readString(Path.of(args[1], i + ".atto"));
            try {
                OresCompiler.parseAndTypeCheckNumericProfile(source, true, "guest.atto");
            } catch (IllegalArgumentException e) {
                if (e.getMessage() == null || !e.getMessage().matches("E_[A-Z_]+:.*")) throw e;
                System.out.println(i + " " + e.getMessage().split(":", 2)[0]);
                continue;
            }
            System.out.println(i + " " + StructTruffleGuest.run(source));
        }
    }
}
