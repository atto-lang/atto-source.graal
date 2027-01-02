package dev.oreslang;

import dev.oreslang.parser.Parser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ClosedStructTest {
    private static final String ABCD = """
            define struct Abcd {
                int foo
                bool bar
            } with {
                constructor(int foo) { self.foo = 5; self.bar = true }
            }
            pub fnc main(): int {
                const Abcd a = Abcd::make(17);
                const Abcd b = Abcd::make{17, false};
                return a.foo * 10 + b.foo;
            }
            """;

    @Test void independentValues() throws Exception {
        assertEquals(67L, StructTruffleGuest.run(ABCD));
    }

    @Test void rejectInvalidBodiesEvenWhenUnused() {
        for (String broken : new String[]{
                ABCD.replace("self.bar = true", ""),
                ABCD.replace("self.bar = true", "self.bar=true; self.bar=false"),
                ABCD.replace("self.foo = 5", "self.foo = self.foo"),
                ABCD.replace("self.foo = 5", "self.foo = false"),
                ABCD.replace("self.foo = 5", "self.foo = \"5\""),
                ABCD.replace("self.foo = 5; self.bar = true", "constructor(1);"),
                ABCD.replace("Abcd::make(17)", "Abcd::make(17, false)"),
                ABCD.replace("Abcd::make{17, false}", "Abcd::make{17}"),
                ABCD + " fnc unexpected():int{return 1;}"}) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(broken), broken);
        }
    }
    @Test void attoBlankFields() {
        String source = """
            define class Pair as
                pub int a;
                constructor(int x, int y) { self.a = x; self.a = y; }
            end
            pub fnc main(): int { let p = new Pair(19, 23); return p.a; }
            """;
        var compiler = new dev.oreslang.compiler.IncrementalCompiler();
        var failure = assertThrows(IllegalArgumentException.class, () ->
                compiler.compile(java.util.Map.of("entry.atto", source)));
        assertTrue(failure.getMessage().contains("at most once"), failure.getMessage());
        compiler.compile(java.util.Map.of("entry.ores", source));
        compiler.compile(java.util.Map.of("entry.atto", source.replace("pub int a", "pub let int a")));
        assertThrows(IllegalArgumentException.class, () ->
                dev.oreslang.compiler.OresCompiler.parseAndTypeCheckNumericProfile(source, true, "entry.atto"));
    }

    @Test void mixedParametersAndDefaults() {
        String source = """
            define struct A as int n; end
            define constructor on A with (x: int, int y? ??= x + 1) { self.n = x + y; }
            define mtd on A calc(n: int, k?: int ??= n * 2): int { return self.n + k; }
            fnc main():int {const A a=A::make(18);return a.calc(3);}
            """;
        Parser.parse(source);
        for (var invalid : new String[]{"self.n", "unknown", "true", "y + 1"}) {
            assertThrows(IllegalArgumentException.class, () -> Parser.parse(source.replace("x + 1", invalid)));
        }
        String tied = """
            define struct A {} with {
                constructor(x?: int ??= 1) {}
                constructor(bool x? ??= false) {}
            }
            fnc main():int { const A a=A::make();return 42; }
            """;
        var error = assertThrows(IllegalArgumentException.class, () -> Parser.parse(tied));
        for (var part : new String[]{"E_AMBIGUOUS","int x?", "bool x?", "A::make"})
            assertTrue(error.getMessage().contains(part),error.getMessage());
        Parser.parse(tied.replace("A::make()", "A::make{}"));
    }
}
