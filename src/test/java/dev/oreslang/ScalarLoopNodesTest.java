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

/** Loops run as Truffle nodes must behave exactly as they do in the evaluator. */
@Timeout(120)
@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class ScalarLoopNodesTest {
    private enum Mode { EVALUATOR, NODES, COMPILED }

    private record Outcome(String output, String failure) { }

    @Test
    void loopsAndTheirCallsRunAsTruffleNodes() throws Exception {
        String program = """
                fnc step(int x): int { return x + 3; }
                pub fnc main(): void {
                  let int total = 0;
                  for (let int i = 0; i < 1000; set i <- i + 1) { set total <- step(total); }
                  stdio.stdout.write(total);
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.scalar_loop_chunks);
                  return;
                }
                """;
        assertEquals("3000|8", run(program, Mode.NODES).output());
        assertEquals("3000|0", run(program, Mode.EVALUATOR).output());
    }

    /** The range check of a sized integer runs in the nodes, and fails where it does in the evaluator. */
    @Test
    void sizedIntegersKeepTheirRangeInALoop() throws Exception {
        for (String type : new String[] {"i8:127:-128", "i16:32767:-32768", "i32:2147483647:-2147483648",
                "u8:255:0", "u16:65535:0", "u32:4294967295:0"}) {
            String[] parts = type.split(":");
            String program = """
                    pub fnc main(): void {
                      let mut T up = START;
                      let mut T down = END;
                      try { for (let int i = 0; i < 1000; set i <- i + 1) { set up <- up + 1; } }
                      catch (e) { stdio.stdout.write(e is type ArithmeticOverflowError); }
                      try { for (let int i = 0; i < 1000; set i <- i + 1) { set down <- down - 1; } }
                      catch (e) { stdio.stdout.write(e is type ArithmeticOverflowError); }
                      stdio.stdout.write("|"); stdio.stdout.write(up);
                      stdio.stdout.write("|"); stdio.stdout.write(down);
                      return;
                    }
                    """.replace("T ", parts[0] + " ").replace("START", String.valueOf(Long.parseLong(parts[1]) - 100))
                    .replace("END", String.valueOf(Long.parseLong(parts[2]) + 100));
            assertEquals("truetrue|" + parts[1] + "|" + parts[2], same(program).output(), type);
        }
        assertEquals("499500|8", run("""
                pub fnc main(): void {
                  let mut i32 total = 0;
                  let mut i32 i = 0;
                  while (i < 1000) { set total <- total + i; set i <- i + 1; }
                  stdio.stdout.write(total);
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.scalar_loop_chunks);
                  return;
                }
                """, Mode.NODES).output());
    }

    /** Startup waits for init() while holding the evaluator; translating must not need the same lock. */
    @Test
    @org.junit.jupiter.api.Timeout(30)
    void initMayRunATranslatedLoop() throws Exception {
        assertEquals("45|1", run("""
                fnc init(): void {
                  let int t = 0;
                  for (let int i = 0; i < 10; set i <- i + 1) { set t <- t + i; }
                  stdio.stdout.write(t);
                  return;
                }
                pub fnc main(): void {
                  stdio.stdout.write("|");
                  stdio.stdout.write(process.descriptor.scalar_loop_chunks);
                  return;
                }
                """, Mode.NODES).output());
    }

    @Test
    void theSchedulerStillInterruptsALongLoop() throws Exception {
        String output = run("""
                pub fnc main(): void {
                  let int total = 0;
                  for (let int i = 0; i < 20000; set i <- i + 1) { set total <- total + i; }
                  stdio.stdout.write(process.descriptor.source_loop_cooperates);
                  return;
                }
                """, Mode.NODES).output();
        // One handoff per 512 back-edges at most, and never fewer than that.
        assertTrue(Long.parseLong(output) >= 20000 / 512 - 1, output);
    }

    @Test
    void controlFlowAndBindingsMatchTheEvaluator() throws Exception {
        Outcome ran = same("""
                fnc pick(int x): int { if Integer.rem(x, 3) == 0; do return -x; fi if Integer.mod(x, 5) == 0; do return x * 2; fi return x; }
                fnc nothing(int x): void { val int y = x; }
                fnc find(int wanted): int {
                  for (let int i = 0; i < 5000; set i <- i + 1) { if i * i >= wanted; do return i; fi }
                  return -1;
                }
                fnc skip(): int {
                  let int seen = 0;
                  let int i = 0;
                  loop do
                    set i <- i + 1;
                    if Integer.rem(i, 2) == 0; do continue; fi
                    if i > 700; do break; fi
                    val int i2 = i + 1;
                    if true; do val int i2 = i * 3; set seen <- seen + i2; fi
                    set seen <- seen + i2;
                    nothing(seen);
                  done
                  return seen + i;
                }
                fnc nested(): int {
                  let int total = 0;
                  for (let int i = 0; i < 40; set i <- i + 1) {
                    for (let int j = 0; j < 40; set j <- j + 1) {
                      if j == 30; do break; fi
                      set total <- total + pick(i * j);
                    }
                  }
                  return total;
                }
                pub fnc main(): void {
                  stdio.println(find(1000000));
                  stdio.println(find(-1));
                  stdio.println(skip());
                  stdio.println(nested());
                  return;
                }
                """);
        assertTrue(ran.output().startsWith("1000\n0\n"), ran.toString());
    }

    @Test
    void everyScalarTypeMatchesTheEvaluator() throws Exception {
        Outcome ran = same("""
                pub fnc main(): void {
                  let float f = 1.5;
                  let bool flip = false;
                  let string text = "";
                  let int bits = 1;
                  for (let int i = 0; i < 300; set i <- i + 1) {
                    set f <- f * 1.01 - 0.25;
                    set flip <- !flip && (f > 0.0 || i < 3);
                    if Integer.rem(i, 50) == 0; do set text <- text + "x"; fi
                    set bits <- ((bits <<< 1) ^^ i) & 65535;
                  }
                  stdio.println(f);
                  stdio.println(flip);
                  stdio.println(text);
                  stdio.println(bits);
                  return;
                }
                """);
        assertTrue(ran.output().contains("xxxxxx"), ran.toString());
    }

    /** A truncating loop would change its answer when it starts to run as nodes, without a type error. */
    @Test
    void intByIntIsADoubleInALoop() throws Exception {
        assertEquals("249750.0|0|1000", same("""
                fnc half(int x): float { return x / 2; }
                pub fnc main(): void {
                  let float sum = 0.0;
                  let int truncated = 0;
                  let int infinite = 0;
                  for (let int i = 0; i < 1000; set i <- i + 1) {
                    set sum <- sum + half(i);
                    if 4 > 9 / 2; do set truncated <- truncated + 1; fi
                    if 1 / (i - i) > 1000000.0; do set infinite <- infinite + 1; fi
                  }
                  stdio.stdout.write(sum);
                  stdio.stdout.write("|");
                  stdio.stdout.write(truncated);
                  stdio.stdout.write("|");
                  stdio.stdout.write(infinite);
                  return;
                }
                """).output());
    }

    @Test
    void failuresLeaveTheSameBindingsAndMessage() throws Exception {
        String loop = """
                fnc risky(int x): int { return Integer.div_trunc(1000, 200 - x); }
                fnc run(): void {
                  let int reached = 0;
                  try {
                    for (let int i = 0; i < 1000; set i <- i + 1) { set reached <- i; %s }
                  } catch (e) { stdio.println("caught"); } finally { stdio.println(reached); }
                  return;
                }
                pub fnc main(): void { run(); %s return; }
                """;
        for (String fault : List.of("val int q = risky(i);", "val int q = Integer.rem(5, 300 - i);",
                "val int q = 4611686018427387904 + (i * 46116860184273879);",
                "val int q = 1 <<< (i - 0);")) {
            assertTrue(same(loop.formatted(fault, "")).output().startsWith("caught"), fault);
        }
        // Uncaught, so the message and source trace reach the host.
        Outcome uncaught = same("""
                fnc risky(int x): int { return Integer.mod(1000, 200 - x); }
                fnc outer(int x): int { val int y = risky(x); return y; }
                pub fnc main(): void {
                  let int total = 0;
                  for (let int i = 0; i < 1000; set i <- i + 1) { set total <- total + outer(i); }
                  return;
                }
                """);
        assertTrue(uncaught.failure().contains("DIVISION_BY_ZERO"), uncaught.failure());
    }

    /** Random programs over the accepted grammar, compared one by one. */
    @Test
    void generatedLoopsMatchTheEvaluator() throws Exception { generated(0, 150, Mode.NODES); }

    /** The same comparison with every loop compiled by Graal before it first runs. */
    @Test
    void compiledLoopsMatchTheEvaluator() throws Exception {
        try (Engine engine = Engine.create()) {
            assumeTrue(engine.getOptions().get("engine.CompileImmediately") != null,
                    "this JDK runs Truffle without Graal");
        }
        generated(150, 190, Mode.COMPILED);
    }

    private static void generated(int from, int to, Mode mode) throws Exception {
        long withNodes = 0;
        for (int seed = from; seed < to; seed++) {
            String program = new Generator(seed).program();
            Outcome nodes = run(program, mode);
            final Outcome evaluator = run(program, Mode.EVALUATOR);
            assertTrue(!evaluator.output().isEmpty(), () -> "seed did not run: " + evaluator + "\n" + program);
            int split = nodes.output().lastIndexOf('#');
            if (split >= 0) {
                withNodes += Long.parseLong(nodes.output().substring(split + 1).trim());
            }
            assertEquals(withoutCount(evaluator), withoutCount(nodes), "seed " + seed + "\n" + program);
        }
        assertTrue(withNodes > to - from, "generated loops must reach the nodes, got " + withNodes);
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
            String helper = "fnc h(int p, int q): int { if " + bool(2, List.of("p", "q")) + "; do return "
                    + number(2, List.of("p", "q")) + "; fi return " + number(1, List.of("p", "q")) + "; }\n";
            StringBuilder body = new StringBuilder();
            List<String> variables = new ArrayList<>(List.of("a", "b", "i"));
            for (int i = 0; i < 4; i++) body.append(statement(2, variables));
            int rounds = 1 + random.nextInt(400);
            return helper + "fnc run(): void { let int a = " + random.nextInt(9) + "; let int b = 7;\n try {\n"
                    + "for (let int i = 0; i < " + rounds + "; set i <- i + 1) {\n" + body + "}\n"
                    + "} catch (e) { stdio.println(\"caught\"); }\n"
                    + "stdio.println(a); stdio.println(b); return; }\n"
                    + "pub fnc main(): void { run(); stdio.stdout.write(\"#\");"
                    + " stdio.stdout.write(process.descriptor.scalar_loop_chunks); return; }\n";
        }

        private String statement(int depth, List<String> variables) {
            return switch (random.nextInt(depth == 0 ? 3 : 6)) {
                case 0 -> "set a <- " + call(variables) + ";\n";
                case 1 -> {
                    String value = number(2, variables);
                    // A variable may not be set from itself.
                    yield "set b <- " + (value.equals("b") ? "(b + 0)" : value) + ";\n";
                }
                case 2 -> {
                    String name = "v" + names++;
                    String text = "val int " + name + " = " + number(1, variables) + ";\n";
                    variables.add(name);
                    yield text;
                }
                case 3 -> "if " + bool(1, variables) + "; do\n" + statement(depth - 1, new ArrayList<>(variables))
                        + "else\n" + statement(depth - 1, new ArrayList<>(variables)) + "fi\n";
                case 4 -> "if " + bool(1, variables) + "; do " + (random.nextInt(4) == 0 ? "break" : "continue") + "; fi\n";
                default -> "if true; do\n" + statement(depth - 1, new ArrayList<>(variables)) + "fi\n";
            };
        }

        private String call(List<String> variables) {
            return "Integer.rem(h(" + number(1, variables) + ", " + number(1, variables) + "), 100003)";
        }

        private String number(int depth, List<String> variables) {
            if (depth == 0 || random.nextInt(4) == 0) {
                return random.nextInt(3) == 0
                        ? Integer.toString(random.nextInt(20)) : variables.get(random.nextInt(variables.size()));
            }
            // Division by zero and overflow happen here on purpose; both must match.
            if (random.nextInt(4) == 0) {
                return "Integer." + List.of("rem", "mod", "div_trunc", "bit_xor").get(random.nextInt(4)) + "("
                        + number(depth - 1, variables) + ", " + number(depth - 1, variables) + ")";
            }
            String operator = List.of("+", "-", "*", "&", "^^").get(random.nextInt(5));
            return "(" + number(depth - 1, variables) + " " + operator + " " + number(depth - 1, variables) + ")";
        }

        private String bool(int depth, List<String> variables) {
            if (depth > 0 && random.nextInt(2) == 0) {
                return "(" + bool(depth - 1, variables) + (random.nextBoolean() ? " && " : " || ")
                        + bool(depth - 1, variables) + ")";
            }
            String operator = List.of("<", "<=", ">", ">=", "==", "!=").get(random.nextInt(6));
            return "(" + number(1, variables) + " " + operator + " " + number(1, variables) + ")";
        }
    }

    /** Both ways, and the program must really have run rather than been rejected. */
    private static Outcome same(String program) throws Exception {
        Outcome evaluator = run(program, Mode.EVALUATOR);
        assertEquals(evaluator, run(program, Mode.NODES), program);
        return evaluator;
    }

    private static Outcome run(String program, Mode mode) throws Exception {
        String previous = System.getProperty("ores.scalarLoops");
        String functions = System.getProperty("ores.compiledFunctions");
        System.setProperty("ores.scalarLoops", mode == Mode.EVALUATOR ? "off" : "on");
        // Whole functions would otherwise take these loops first: see SourceCodeTest.
        System.setProperty("ores.compiledFunctions", "off");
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
            context.eval(Source.newBuilder(OresLanguage.ID, program, "scalar-loop.atto").build());
        } catch (PolyglotException failed) {
            failure = failed.getMessage();
        } finally {
            if (previous == null) System.clearProperty("ores.scalarLoops");
            else System.setProperty("ores.scalarLoops", previous);
            if (functions == null) System.clearProperty("ores.compiledFunctions");
            else System.setProperty("ores.compiledFunctions", functions);
        }
        return new Outcome(output.toString(StandardCharsets.UTF_8), failure);
    }
}
