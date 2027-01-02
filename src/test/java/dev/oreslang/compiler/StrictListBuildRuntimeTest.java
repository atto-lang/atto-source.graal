package dev.oreslang.compiler;

import dev.oreslang.OresLanguage;
import dev.oreslang.nodes.OresEvalRootNode;
import dev.oreslang.runtime.IsolatePolicy;
import java.nio.file.Path;
import java.util.Map;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

/** Execute the ordinary, tree-shaken AST through the existing prechecked host entry. */
public final class StrictListBuildRuntimeTest {
    private static int execute(String id, String text) {
        var program = OresCompiler.compileForBuildStrictAtto(text, BuildOptions.library(Map.of())).program();
        var unit = Source.newBuilder(OresLanguage.ID, text, id).mimeType(OresLanguage.MIME_TYPE)
                .cached(false).buildLiteral();
        try (var context = IsolatePolicy.developer().restrictedContextBuilder().build()) {
            Value guest;
            try (var lease = OresLanguage.openPrecheckedProgram(id, text, program)) {
                guest = context.parse(unit);
            }
            guest.execute(OresEvalRootNode.LINK_ONLY_COMMAND);
            guest.execute(OresEvalRootNode.INIT_ONLY_COMMAND);
            return guest.execute(OresEvalRootNode.MAIN_ONLY_COMMAND).asInt();
        }
    }

    private static void check(String name, String source, int expected) {
        int result = execute(name + ".atto", source);
        if (result != expected)
            throw new AssertionError(name + " returned " + result + ", expected " + expected);
    }

    public static void main(String[] args) throws Exception {
        String squares = """
                pub fnc squares(List<int> numbers): List<int> {
                    val List<int> result = list! for x in numbers, when x > 3, -> x * x;
                    return result;
                }
                pub fnc main(): int {
                    val List<int> xs = [3, 5, 4, 5];
                    val List<int> result = squares(xs);
                    val List<int> expected = [25, 16, 25];
                    return if result eq expected then 42 else 17 fi;
                }
                """;
        check("runtime", squares, 42);
        check("wrong-order", squares.replace("[25, 16, 25]", "[25, 25, 16]"), 17);
        check("empty", squares.replace("[3, 5, 4, 5]", "[]").replace("[25, 16, 25]", "[]"), 42);
        check("filtered", squares.replace("[3, 5, 4, 5]", "[3, 1]").replace("[25, 16, 25]", "[]"), 42);
        check("different", squares.replace("[3, 5, 4, 5]", "[7, 1, 4]").replace("[25, 16, 25]", "[49, 16]"), 42);
        Path root = Path.of(args[0]);
        for (String id : new String[] {"LC01", "LC02", "LC03", "LC04", "LC05", "LC06",
                                       "LC07", "LC27", "LC28", "LC30", "LC31"})
            check(id, StrictListBuildTest.fixture(root, id), 42);
        System.out.println("Strict list runtime passed 5 argument cases and 11 positive fixtures");
    }
}
