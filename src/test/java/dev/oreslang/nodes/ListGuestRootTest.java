package dev.oreslang.nodes;

import com.oracle.truffle.api.Truffle;
import dev.oreslang.parser.ListPlan;
import java.nio.file.Files;
import java.nio.file.Path;

public final class ListGuestRootTest {
    public static void main(String[] args) throws Exception {
        System.out.println("JVM Truffle runtime " + Truffle.getRuntime().getClass().getName());
        if (args.length == 0) throw new AssertionError("missing guest programs");
        for (String file : args) {
            var target = ListGuestRoot.compile(ListPlan.check(Files.readString(Path.of(file))));
            int expected = file.endsWith("/reversed.atto") ? 1 : 42;
            for (int i = 0; i < 32; i++) {
                Object result = target.call();
                if (!Integer.valueOf(expected).equals(result))
                    throw new AssertionError(file + " call " + i + " returned " + result);
            }
            System.out.println(file + " target returned " + expected);
        }
    }
}
