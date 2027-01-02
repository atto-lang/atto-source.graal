package dev.oreslang;

import dev.oreslang.compiler.OresCompiler;
import org.graalvm.polyglot.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

/** A plain parameter of a generic function borrows, as it does without type parameters. */
final class GenericLoanTest {
    private static final String SHARED = """
            define class Cell as
              pub let int n;
              constructor(int n) { self.n = n; }
            end
            fnc map<T, U>(Array<T> values, (fnc(T) => U) change): Array<U> {
              let mut Array<U> changed = new Array<U>();
              for (let mut int at = 0; at < values.size; at++) { changed.add(change(values[at])); }
              return changed;
            }
            fnc count<T>(Array<T> values): int { return values.size; }
            fnc number(Cell cell): int { return cell.n; }
            fnc twice(int n): int { return n * 2; }
            """;

    private static long run(String program) {
        OresCompiler.parseAndTypeCheck(program);
        try (Context context = Context.create(OresLanguage.ID)) {
            return context.eval(OresLanguage.ID, program).asLong();
        }
    }

    @Test
    void theCallerKeepsTheArray() {
        assertEquals(6, run(SHARED + """
                pub fnc main(): int {
                  val Array<int> n = [1, 2];
                  return count<int>(n) + count(n) + n.size;
                }"""));
    }

    @Test
    void objectsAreLentToTheFunction() {
        assertEquals(1254, run(SHARED + """
                pub fnc main(): int {
                  val Array<Cell> cells = [new Cell(2), new Cell(5)];
                  val Array<int> first = map<Cell, int>(cells, number);
                  val Array<int> again = map<Cell, int>(cells, number);
                  val Array<int> doubled = map<int, int>(first, twice);
                  return doubled[1] * 125 + first[0] + again[0];
                }"""));
    }

    @Test
    void aModuleFunctionBorrowsToo() {
        assertEquals(4, run("""
                define module lists as
                  pub fnc count<T>(Array<T> values): int { return values.size; }
                end
                pub fnc main(): int { val Array<int> n = [1, 2]; return lists.count<int>(n) + lists.count(n); }"""));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Array<T>         | return values;              | E_MOVED",
            "Option<Array<T>> | return Some(take! values);  | E_MOVED",
            "T                | return values[0];           | E_MOVE_UNPROVEN",
            "Option<T>        | return Some(values[0]);     | E_MOVE_UNPROVEN",
    })
    void aFunctionThatKeepsTheArrayStillMovesIt(String result, String body, String expected) {
        String program = SHARED + """
                fnc keep<T>(Array<T> values): %s { %s }
                pub fnc main(): int { val Array<Cell> n = [new Cell(1)]; val kept = keep<Cell>(n); return n.size; }
                """.formatted(result, body);
        RuntimeException failure = assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(program));
        assertTrue(failure.getMessage().contains(expected), failure::getMessage);
    }

    /**
     * `size_of` only reads a parameter that looks the same as the one of `keep`, so its
     * argument is lent. That says nothing about `keep`, which gives the array on.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "fnc keep<T>(Array<T> all): Array<T> { return all; } | val b = keep(n); val c = keep(n);",
            "define class Box<T> as pub let int k; constructor(int k) { self.k = k; } pub fnc keep(Array<T> all): Array<T> { return all; } end "
                    + "| val box = new Box<Array<int>>(1); val b = box.keep(n); val c = box.keep(n);",
            "fnc keep<T>(Array<T> all): T { return all.get(0); } | val b = keep(n); val c = keep(n);",
    })
    void anotherFunctionWithTheSameParameterDoesNotDecide(String declaration, String calls) {
        String program = "fnc size_of(Array<Array<int>> all): int { return all.size; }\n" + declaration
                + "\npub fnc main(): int { val Array<Array<int>> n = [[7, 2]]; val a = size_of(n); " + calls
                + " return a + b.size + c.size; }";
        RuntimeException failure = assertThrows(RuntimeException.class, () -> OresCompiler.parseAndTypeCheck(program));
        assertTrue(failure.getMessage().contains("E_MOVED"), failure::getMessage);
    }
}
