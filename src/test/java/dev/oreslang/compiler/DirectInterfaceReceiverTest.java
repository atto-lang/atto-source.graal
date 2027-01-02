package dev.oreslang.compiler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class DirectInterfaceReceiverTest {
    @TempDir Path root;

    private static final String COUNTERS = """
            define interface Counter as
              step(mut self)(int by): int;
              read(): int;
            end
            define class Up implements Counter as
              let int n = 10;
              pub step(mut self)(int by): int { self.n = self.n + by; return self.n; }
              pub read(): int { return self.n; }
            end
            define class Down implements Counter as
              let int n = 32;
              pub step(int by): int { self.n = self.n - by; return self.n; }
              pub read(): int { return self.n; }
            end
            fnc move_by(mut Counter c, int n): int { return c.step(n); }
            fnc inspect(Counter c): int { return c.read(); }
            pub fnc main(): int {
              val a = new Up();
              val b = new Down();
              val first = move_by(borrow! a, 3);
              val second = move_by(borrow! b, 7);
              return first * 10000 + second * 100 + inspect(a) + inspect(b);
            }
            """;

    @Test
    void dispatchesTwoImplementationsAndKeepsBothOwners() throws Exception {
        Path entry = Files.writeString(root.resolve("main.atto"), COUNTERS);
        Path output = root.resolve("classes");
        var generated = StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output);
        assertTrue(generated.javaSource().contains("implements I"));
        try (var loader = new URLClassLoader(new URL[]{output.toUri().toURL()}, getClass().getClassLoader())) {
            assertEquals(132538L, loader.loadClass(generated.binaryName()).getMethod("run").invoke(null));
        }
    }

    private void reject(String program, String diagnostic) throws Exception {
        Path entry = Files.writeString(root.resolve("main.atto"), program);
        Path output = root.resolve("classes");
        var error = assertThrows(RuntimeException.class,
                () -> StaticNominalAotCompiler.compileExecutable(entry, Map.of(), output));
        assertTrue(error.getMessage().contains(diagnostic), error::toString);
        assertFalse(Files.exists(output));
    }

    @Test
    void refusesAReadOnlyLoan() throws Exception {
        reject(COUNTERS.replace("mut Counter c", "borrow Counter c"), "E_MUTABILITY");
    }

    @Test
    void refusesAReadOnlyOwner() throws Exception {
        reject(COUNTERS.replace("val a =", "let a ="), "E_MUTABILITY");
    }

    @Test
    void refusesAWriterBehindAReadOnlySlot() throws Exception {
        reject(COUNTERS.replace("step(mut self)(int by): int;", "step(int by): int;"), "read-only");
    }
}
