package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

final class ConditionalScalarGuestTest {
    // atto-spec conformance/pure-conditionals-scalar-v1.json, columns for -12 through 20.
    @Test @Timeout(120)
    void evaluateScalarCorpus() throws Exception {
        var seen = new HashSet<String>();
        int count = 0;
        for (String row : Files.readAllLines(Path.of("tests/fixtures/conditional-scalar-v1.tsv"))) {
            String[] columns = row.split("\\t", -1);
            assertEquals(35, columns.length);
            assertTrue(seen.add(columns[0]));
            for (int x = -12; x <= 20; x++) {
                String name = columns[0] + "-" + x + ".atto";
                String source = columns[1].replace("pub fnc main(int x)", "fnc scalar_case(int x)")
                        + "\n pub fnc main(): int { return scalar_case(" + x + "); }";
                assertNotEquals(columns[1], source);
                var checked = OresCompiler.parseAndTypeCheckStrictAtto(source);
                String expected = columns[x + 14];
                try (var lease = OresLanguage.openPrecheckedProgram(name, source, checked);
                     var context = Context.newBuilder(OresLanguage.ID).allowAllAccess(false).build()) {
                    var guest = Source.newBuilder(OresLanguage.ID, source, name).build();
                    if ("checked_overflow".equals(expected)) {
                        var error = assertThrows(PolyglotException.class, () -> context.eval(guest), name);
                        assertTrue(error.isGuestException(), name);
                        assertTrue(error.getMessage().contains("ORES_I64_OVERFLOW"), name);
                    } else {
                        assertEquals(Integer.parseInt(expected), context.eval(guest).asInt(), name);
                    }
                }
                count++;
            }
        }
        assertEquals(396, count);
    }
}
