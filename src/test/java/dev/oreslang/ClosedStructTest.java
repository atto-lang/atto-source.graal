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
}
