package dev.oreslang.runtime;

import dev.oreslang.compiler.ActorProgramAotCompiler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Programs with ordinary actors, compiled directly and run without an interpreter. */
@Timeout(60)
final class CompiledActorProgramTest {
    @TempDir Path root;
    private int programs;

    private record Result(int status, List<String> lines, String errors) { }

    @SuppressWarnings("unchecked")
    private Result run(String source) throws Exception {
        Path entry = Files.writeString(root.resolve("program" + programs + ".atto"), source);
        Path classes = root.resolve("classes" + programs++);
        var generated = ActorProgramAotCompiler.compile(entry, Map.of(), classes);
        for (String java : generated.javaSources().values()) {
            assertFalse(java.contains("dev.oreslang.nodes"), "the interpreter");
            assertFalse(java.contains("Ast."), "the syntax tree");
        }
        try (var loader = new URLClassLoader(new URL[]{classes.toUri().toURL()}, getClass().getClassLoader())) {
            Class<?> program = loader.loadClass(generated.binaryName());
            var actors = (List<CompiledActorGuest.ActorDescriptor>) program.getMethod("actors").invoke(null);
            var start = program.getMethod("start", CompiledActorGuest.class);
            var out = new ByteArrayOutputStream();
            var err = new ByteArrayOutputStream();
            int status = CompiledActorGuest.run(new String[0], actors, host -> {
                try { return (long) start.invoke(null, host); }
                catch (java.lang.reflect.InvocationTargetException failure) {
                    throw failure.getCause() instanceof Exception cause ? cause : failure;
                }
            }, new PrintStream(out, false, StandardCharsets.UTF_8), new PrintStream(err, false, StandardCharsets.UTF_8));
            return new Result(status, out.toString(StandardCharsets.UTF_8).lines().toList(), err.toString(StandardCharsets.UTF_8));
        }
    }

    private void refused(String source, String reason) throws Exception {
        Path entry = Files.writeString(root.resolve("program" + programs + ".atto"), source);
        Path classes = root.resolve("classes" + programs++);
        var refusal = assertThrows(IllegalArgumentException.class,
                () -> ActorProgramAotCompiler.compile(entry, Map.of(), classes));
        assertTrue(refusal.getMessage().contains(reason), refusal::toString);
        assertFalse(Files.exists(classes), "a refused program leaves no files");
    }

    /** %s stands where a message fails. */
    private static final String COUNTER = """
            define actor Counter as
              state {
                let int total = 0;
                let String log = "";
                val bool loud = true;
              }
              private init(int first, String name): void using state.write {
                self.handle_state(critical-write |s| -> { set s.total <- first; set s.log <- name; });
              }
              private fnc twice(int n): int { return n + n; }
              private fnc add(int n): int using state.write {
                return self.handle_state(critical-write |s| -> { set s.total <- s.total + n; return s.total; });
              }
              receive(ActorMail<int> mail): void using state.read, state.write {
                val int n = mail.value;
                val int now = self.add(self.twice(n));
                %s
                val String name = self.handle_state(critical-read |s| -> s.log);
                stdio.println(name + " " + to_string(mail.sequence) + " " + to_string(now));
                return;
              }
            end
            pub fnc main(): int {
              val a = spawn Counter(100, "a");
              for (let int i = 1; i < 6; set i <- i + 1) { a.send(i); }
              return 7;
            }
            """;

    @Test
    void messagesArriveInOrderAndStateStays() throws Exception {
        Result result = run(COUNTER.formatted(""));
        assertEquals(List.of("a 0 102", "a 1 106", "a 2 112", "a 3 120", "a 4 130"), result.lines());
        assertEquals(7, result.status());
        assertEquals("", result.errors());
    }

    @Test
    void failedMessageIsUndoneAndTheActorGoesOn() throws Exception {
        for (String failure : List.of("throw!", "panic!")) {
            Result result = run(COUNTER.formatted("if n eq 3 do " + failure + " new Error(\"no threes\"); fi"));
            // 106 + 8: the 6 of the third message is gone, and init has not run again.
            assertEquals(List.of("a 0 102", "a 1 106", "a 3 114", "a 4 124"), result.lines(), failure);
            assertEquals("actor Counter restarted after a failure: no threes\n", result.errors());
            assertEquals(7, result.status());
        }
    }

    @Test
    void textStateIsUndoneToo() throws Exception {
        Result result = run("""
                define actor Log as
                  state { let String text = ""; }
                  receive(ActorMail<String> mail): void using state.read, state.write {
                    val String more = mail.value;
                    self.handle_state(critical-write |s| -> { set s.text <- s.text + more; });
                    if more eq "bad" do throw! new Error("refused"); fi
                    stdio.println(self.handle_state(critical-read |s| -> s.text));
                  }
                end
                pub fnc main(): int {
                  val log = spawn Log();
                  log.send("ab"); log.send("bad"); log.send("cdé"); log.send("");
                  return 0;
                }
                """);
        assertEquals(List.of("ab", "abcdé", "abcdé"), result.lines());
    }

    @Test
    void actorsStartActorsAndSendToReferences() throws Exception {
        Result result = run("""
                define actor Sink as
                  state { let int seen = 0; }
                  receive(ActorMail<int> mail): void using state.write {
                    val int n = mail.value;
                    val int seen = self.handle_state(critical-write |s| -> { set s.seen <- s.seen + n; return s.seen; });
                    if seen eq 60 do stdio.println("all"); fi
                  }
                end
                define serial actor Source as
                  receive(ActorMail<bool> mail): void {
                    val sink = spawn Sink();
                    if mail.value do self.pass_on(sink, 3); fi
                  }
                  private fnc pass_on(ActorRef<Sink> sink, int rounds): void {
                    for (let int i = 0; i < rounds; set i <- i + 1) { sink.send(20); }
                  }
                end
                pub fnc main(): void {
                  val source = spawn Source();
                  source.send(false);
                  source.send(true);
                }
                """);
        assertEquals(List.of("all"), result.lines());
        assertEquals(0, result.status());
    }

    @Test
    void failureOfMainIsReported() throws Exception {
        Result result = run("""
                define actor Quiet as
                  receive(ActorMail<int> mail): void { return; }
                end
                pub fnc main(): int {
                  spawn Quiet();
                  if 1 < 2 do throw! new Error("stop here"); fi
                  return 0;
                }
                """);
        assertEquals(1, result.status());
        assertEquals("main failed: stop here\n", result.errors());
    }

    @Test
    void actorThatKeepsFailingEndsTheProgramWithAnError() throws Exception {
        Result result = run("""
                define actor Broken as
                  receive(ActorMail<int> mail): void { panic! new Error("always"); }
                end
                pub fnc main(): int {
                  val broken = spawn Broken();
                  for (let int i = 0; i < 20; set i <- i + 1) { broken.send(i); }
                  return 0;
                }
                """);
        assertEquals(2, result.status());
        assertTrue(result.errors().contains("actor Broken ended after a failure: always"), result.errors());
    }

    @Test
    void unchangedActorKeepsItsIdentityWhenTheProgramChanges() throws Exception {
        Path first = Files.writeString(root.resolve("first.atto"), COUNTER.formatted(""));
        Path second = Files.writeString(root.resolve("second.atto"), COUNTER.formatted("").replace("return 7;", "return 8;"));
        var a = ActorProgramAotCompiler.compile(first, Map.of(), root.resolve("first")).javaSources().keySet();
        var b = ActorProgramAotCompiler.compile(second, Map.of(), root.resolve("second")).javaSources().keySet();
        var common = new java.util.HashSet<>(a);
        common.retainAll(b);
        assertEquals(1, common.size());
        assertTrue(common.iterator().next().contains(".Actor_"));
    }

    @Test
    void programsOutsideTheSupportedPartAreRefused() throws Exception {
        String main = "\npub fnc main(): int { val a = spawn A(); return 0; }\n";
        refused("define actor A as\n  receive(ActorMail<Array<int>> mail): void { return; }\nend" + main,
                "actor messages are int, bool or String");
        refused("define actor A as\n  receive(ActorMail<int> mail): void { return; }\n  tear_down(): void { return; }\nend" + main,
                "tear_down of A");
        refused("pub fnc main(): int { val a = spawn Missing(); return 0; }\n", "Missing");
    }
}
