package dev.oreslang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** Functions run as Truffle bytecode must behave exactly as they do in the evaluator. */
@Timeout(180)
@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class SourceCodeTest {
    private enum Mode { EVALUATOR, BYTECODE, COMPILED }

    private record Outcome(String output, String failure) { }

    private static final String COUNT = """
            stdio.stdout.write("#");
            stdio.stdout.write(process.descriptor.compiled_function_calls);
            """;

    @Test
    void functionsWithArraysNestedLoopsAndLoopingCallsRunAsBytecode() throws Exception {
        String program = """
                fnc contains(Array<int> values, int wanted): bool {
                  for (let int i = 0; i < values.size; set i <- i + 1) { if values.get(i) == wanted; do return true; fi }
                  return false;
                }
                fnc distinct(int count, int spread): Array<int> {
                  val seen = new Array<int>();
                  for (let int i = 0; i < count; set i <- i + 1) {
                    val int next = Integer.rem(i * i, spread);
                    if !contains(borrow! seen, next); do seen.add(next); fi
                  }
                  return take! seen;
                }
                fnc total(int count, int spread): int {
                  val mine = distinct(count, spread);
                  let int sum = 0;
                  for (const item of mine) {
                    for (let int k = 0; k < 3; set k <- k + 1) { set sum <- sum + item * k; }
                  }
                  mine.set(0, sum);
                  return mine.get(0) + mine.size;
                }
                pub fnc main(): void {
                  stdio.println(total(900, 317));
                """ + COUNT + "return; }\n";
        Outcome bytecode = same(program);
        assertTrue(bytecodeCalls(bytecode) >= 1, bytecode.toString());
        assertEquals(0, bytecodeCalls(run(program, Mode.EVALUATOR)));
    }

    /** A pause inside a called function must pause, and later resume, its callers too. */
    /** Startup waits for init() while holding the evaluator; translating must not need the same lock. */
    @Test
    @Timeout(30)
    void initMayRunTranslatedFunctions() throws Exception {
        assertEquals("45#1", run("""
                fnc sum(int n): int {
                  let int t = 0;
                  for (let int i = 0; i < n; set i <- i + 1) { set t <- t + i; }
                  return t;
                }
                fnc init(): void { stdio.stdout.write(sum(10)); return; }
                pub fnc main(): void {
                """ + COUNT + "return; }\n", Mode.BYTECODE).output());
    }

    @Test
    void longWorkPausesInsideACalledFunction() throws Exception {
        String output = run("""
                fnc inner(int start): int {
                  let int sum = start;
                  for (let int i = 0; i < 3000; set i <- i + 1) { set sum <- Integer.rem(sum + i, 100003); }
                  return sum;
                }
                fnc outer(): int {
                  let int sum = 1;
                  for (let int i = 0; i < 10; set i <- i + 1) { set sum <- sum * 2 + inner(sum) - inner(i); }
                  return sum;
                }
                pub fnc main(): void {
                  val int sum = outer();
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                """ + COUNT + "return; }\n", Mode.BYTECODE).output();
        String[] parts = output.split("#");
        assertTrue(Long.parseLong(parts[0]) >= 60_000 / 512 - 1, output);
        assertTrue(Long.parseLong(parts[1].trim()) >= 1, output);
    }

    @Test
    void failuresMatchTheEvaluator() throws Exception {
        String program = """
                fnc deep(Array<int> values, int at): int {
                  let int sum = 0;
                  for (let int i = 0; i < 700; set i <- i + 1) { set sum <- sum + i; %s }
                  return sum;
                }
                fnc run(): int {
                  val values = new Array<int>();
                  values.add(4);
                  let int sum = 0;
                  for (let int i = 0; i < 3; set i <- i + 1) { set sum <- sum + deep(borrow! values, i); }
                  return sum;
                }
                fnc guarded(): void {
                  try { stdio.println(run()); } catch (e) { stdio.println("caught"); }
                  return;
                }
                pub fnc main(): void { %s stdio.stdout.write("end"); return; }
                """;
        for (String fault : List.of("val int q = values.get(at);", "val int q = values.get(0 - 1 - i);",
                "val int q = Integer.rem(i, 600 - i);", "val int q = Integer.div_trunc(1, 600 - i);",
                "val int q = 4611686018427387904 + (i * 46116860184273879);",
                "if i == 650; do throw! new Error(\"stop\"); fi")) {
            Outcome caught = same(program.formatted(fault, "guarded();"));
            assertTrue(caught.output().contains("caught"), caught + "\n" + fault);
            // Uncaught, so the message and source trace reach the host.
            Outcome uncaught = same(program.formatted(fault, "val int r = run();"));
            assertTrue(!uncaught.failure().isEmpty(), uncaught + "\n" + fault);
        }
    }

    /** A truncating function would change its answer when it is compiled, without a type error. */
    @Test
    void intByIntIsADoubleInALoopingFunction() throws Exception {
        assertEquals("172.25|0|700end", same("""
                fnc run(int b, int zero): void {
                  let float sum = 0.0;
                  let int truncated = 0;
                  let int infinite = 0;
                  for (let int i = 0; i < 700; set i <- i + 1) {
                    if i < b; do set sum <- sum + i / 4 - i / 8; fi
                    if 4 > 9 / 2; do set truncated <- truncated + 1; fi
                    if 1 / zero > 1000000.0; do set infinite <- infinite + 1; fi
                  }
                  stdio.stdout.write(sum);
                  stdio.stdout.write("|");
                  stdio.stdout.write(truncated);
                  stdio.stdout.write("|");
                  stdio.stdout.write(infinite);
                  return;
                }
                pub fnc main(): void { run(53, 0); stdio.stdout.write("end"); return; }
                """).output());
    }

    @Test
    void loopFormsShadowingAndEarlyExitsMatchTheEvaluator() throws Exception {
        Outcome ran = same("""
                fnc find(int wanted): int {
                  let int i = 0;
                  loop do
                    set i <- i + 1;
                    if Integer.rem(i, 2) == 0; do continue; fi
                    for (let int j = 0; j < 9; set j <- j + 1) {
                      if j == 5; do break; fi
                      if i * j == wanted; do return i * 1000 + j; fi
                    }
                    if i > 600; do break; fi
                  done
                  return -i;
                }
                fnc text(int n): string {
                  let string out = "";
                  let bool flip = false;
                  let float f = 1.0;
                  for (let int i = 0; i < n; set i <- i + 1) {
                    set flip <- !flip && (f > 0.5 || i < 3);
                    set f <- f * 1.25 - 0.5;
                    if flip; do val string out2 = out + "y"; set out <- out2; else set out <- out + "n"; fi
                  }
                  return flip ? out : out + "!";
                }
                fnc rows(int n): Array<Array<int>> {
                  val all = new Array<Array<int>>();
                  for (let int i = 0; i < n; set i <- i + 1) {
                    val row = new Array<int>();
                    for (let int j = 0; j < i; set j <- j + 1) { row.add(i * j); }
                    all.add(take! row);
                  }
                  return take! all;
                }
                pub fnc main(): void {
                  stdio.println(find(1796));
                  stdio.println(find(-1));
                  stdio.println(text(40));
                  val all = rows(5);
                  stdio.println(all.size);
                  stdio.println(all.get(4).get(3));
                """ + COUNT + "return; }\n");
        assertTrue(bytecodeCalls(ran) >= 4, ran.toString());
        assertTrue(ran.output().contains("449004\n"), ran.toString());
    }

    /** Recursion stays in the evaluator, whose frames are on the heap and counted. */
    @Test
    void recursionStaysInTheEvaluator() throws Exception {
        Outcome ran = same("""
                fnc sum(int n): int {
                  let int extra = 0;
                  for (let int i = 0; i < 2; set i <- i + 1) { set extra <- extra + i; }
                  if n == 0; do return extra; fi
                  val int rest = sum(n - 1);
                  return rest + extra;
                }
                pub fnc main(): void {
                  stdio.println(sum(40));
                """ + COUNT + "return; }\n");
        assertTrue(ran.output().startsWith("41\n"), ran.toString());
        assertEquals(0, bytecodeCalls(ran));
    }

    /** Random programs over the accepted grammar, compared one by one. */
    @Test
    void generatedFunctionsMatchTheEvaluator() throws Exception { generated(0, 150, Mode.BYTECODE); }

    /** The same comparison with every function compiled by Graal before it first runs. */
    @Test
    void compiledFunctionsMatchTheEvaluator() throws Exception {
        try (Engine engine = Engine.create()) {
            assumeTrue(engine.getOptions().get("engine.CompileImmediately") != null,
                    "this JDK runs Truffle without Graal");
        }
        generated(150, 175, Mode.COMPILED);
    }

    private static void generated(int from, int to, Mode mode) throws Exception {
        long calls = 0;
        int finished = 0;
        for (int seed = from; seed < to; seed++) {
            String program = new Generator(seed).program();
            Outcome bytecode = run(program, mode);
            Outcome evaluator = run(program, Mode.EVALUATOR);
            assertTrue(evaluator.output().contains("#"), () -> "did not run: " + evaluator + "\n" + program);
            assertEquals(withoutCount(evaluator), withoutCount(bytecode), "seed " + seed + "\n" + program);
            calls += bytecodeCalls(bytecode);
            if (!evaluator.output().contains("caught")) finished++;
        }
        assertTrue(calls >= to - from, "generated functions must reach the bytecode, got " + calls);
        assertTrue(finished >= (to - from) / 4, "too few programs ran to their end: " + finished);
    }

    private static long bytecodeCalls(Outcome outcome) {
        return Long.parseLong(outcome.output().substring(outcome.output().lastIndexOf('#') + 1).trim());
    }

    private static Outcome withoutCount(Outcome outcome) {
        int split = outcome.output().lastIndexOf('#');
        return split < 0 ? outcome : new Outcome(outcome.output().substring(0, split), outcome.failure());
    }

    private static final class Generator {
        private final Random random;
        private int names;
        private Generator(int seed) { random = new Random(seed); }

        private String program() {
            // g loops over the array, f loops and calls g, run only catches.
            String g = "fnc g(mut Array<int> xs, int p): int {\n let int a = p; let int b = 3;\n"
                    + loop(2, List.of("a", "b", "p"), false) + " return " + number(1, List.of("a", "b", "p")) + "; }\n";
            String f = "fnc f(int p): int {\n val xs = new Array<int>(); xs.add(p); xs.add(5); xs.add(2);\n"
                    + " let int a = 1; let int b = 7;\n" + loop(2, List.of("a", "b", "p"), true)
                    + " for (const x of xs) { set a <- Integer.rem(a, 1009) + x; }\n return a; }\n";
            return g + f + "fnc run(): void { try { stdio.println(f(" + random.nextInt(9)
                    + ")); } catch (e) { stdio.println(\"caught\"); } return; }\n"
                    + "pub fnc main(): void { run();\n" + COUNT + "return; }\n";
        }

        private String loop(int depth, List<String> outer, boolean calls) {
            String i = "i" + names++;
            List<String> variables = new ArrayList<>(outer);
            variables.add(i);
            StringBuilder body = new StringBuilder();
            for (int n = 0; n < 3; n++) body.append(statement(depth - 1, variables, calls));
            return "for (let int " + i + " = 0; " + i + " < " + (1 + random.nextInt(depth == 2 ? 60 : 12)) + "; "
                    + "set " + i + " <- " + i + " + 1) {\n" + body + "}\n";
        }

        private String statement(int depth, List<String> variables, boolean calls) {
            return switch (random.nextInt(depth == 0 ? 5 : 8)) {
                case 0 -> "set a <- Integer.rem(" + number(2, variables) + ", 100003);\n";
                case 1 -> "set b <- Integer.rem(" + number(2, variables) + ", 977);\n";
                case 2 -> {
                    String name = "v" + names++;
                    String text = "val int " + name + " = " + number(1, variables) + ";\n";
                    variables.add(name);
                    yield text;
                }
                case 3 -> random.nextBoolean() ? "if xs.size < 40; do xs.add(" + number(1, variables) + "); fi\n"
                        : "xs.set(" + index(variables) + ", " + number(1, variables) + ");\n";
                case 4 -> calls ? "set b <- Integer.rem(g(borrow! mut xs, " + number(1, variables) + "), 977);\n"
                        : "set a <- a + xs.get(" + index(variables) + ");\n";
                case 5 -> loop(depth, variables, false);
                case 6 -> "if " + bool(variables) + "; do\n" + statement(depth - 1, new ArrayList<>(variables), calls)
                        + "else\n" + statement(depth - 1, new ArrayList<>(variables), calls) + "fi\n";
                default -> "if " + bool(variables) + "; do "
                        + (random.nextInt(4) == 0 ? "break" : "continue") + "; fi\n";
            };
        }

        /** Usually in range; sometimes not, on purpose. */
        private String index(List<String> variables) {
            return random.nextInt(12) == 0 ? number(1, variables)
                    : "Integer.mod(" + number(1, variables) + ", xs.size)";
        }

        private String number(int depth, List<String> variables) {
            if (depth == 0 || random.nextInt(4) == 0) {
                return random.nextInt(3) == 0
                        ? Integer.toString(random.nextInt(20)) : variables.get(random.nextInt(variables.size()));
            }
            if (random.nextInt(12) == 0) {
                return "Integer." + List.of("rem", "mod", "div_trunc").get(random.nextInt(3)) + "("
                        + number(depth - 1, variables) + ", " + number(depth - 1, variables) + ")";
            }
            String operator = List.of("+", "-", "*", "&", "^^").get(random.nextInt(5));
            return "(" + number(depth - 1, variables) + " " + operator + " " + number(depth - 1, variables) + ")";
        }

        private String bool(List<String> variables) {
            String operator = List.of("<", "<=", ">", ">=", "==", "!=").get(random.nextInt(6));
            return "(" + number(1, variables) + " " + operator + " " + number(1, variables) + ")";
        }
    }

    /** Both ways, apart from the count of bytecode calls. Returns the bytecode run. */
    private static Outcome same(String program) throws Exception {
        Outcome bytecode = run(program, Mode.BYTECODE);
        assertEquals(withoutCount(run(program, Mode.EVALUATOR)), withoutCount(bytecode), program);
        return bytecode;
    }

    private static Outcome run(String program, Mode mode) throws Exception {
        String loops = System.getProperty("ores.scalarLoops");
        String functions = System.getProperty("ores.compiledFunctions");
        System.setProperty("ores.scalarLoops", "off");
        System.setProperty("ores.compiledFunctions", mode == Mode.EVALUATOR ? "off" : "on");
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        String failure = "";
        Context.Builder builder = Context.newBuilder(OresLanguage.ID).out(output).err(output)
                .option("engine.WarnInterpreterOnly", "false"); // it would be read as program output
        if (mode == Mode.COMPILED) {
            builder.allowExperimentalOptions(true)
                    .option("engine.CompileImmediately", "true")
                    .option("engine.BackgroundCompilation", "false");
        }
        try (Context context = builder.build()) {
            context.eval(Source.newBuilder(OresLanguage.ID, program, "source-code.atto").build());
        } catch (PolyglotException failed) {
            failure = failed.getMessage();
        } finally {
            restore("ores.scalarLoops", loops);
            restore("ores.compiledFunctions", functions);
        }
        return new Outcome(output.toString(StandardCharsets.UTF_8), failure);
    }

    private static void restore(String name, String value) {
        if (value == null) System.clearProperty(name);
        else System.setProperty(name, value);
    }
}
