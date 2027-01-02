package dev.oreslang;

import dev.oreslang.runtime.ExecutionProfile;
import dev.oreslang.runtime.IsolatePolicy;
import dev.oreslang.runtime.LinkedProgramRunner;
import dev.oreslang.runtime.PermissionCheckMode;
import dev.oreslang.runtime.RuntimePermissions;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/** A failed step is undone inside the arrays, objects and maps of the state too, and the actor goes on (atto-spec chapter 18). */
@Timeout(120)
final class ActorStateUndoGuestTest {
    @TempDir Path temp;

    private int run(String program, ByteArrayOutputStream out, ByteArrayOutputStream err) throws Exception {
        return LinkedProgramRunner.runWithInput(Files.writeString(temp.resolve("main.atto"), program),
                IsolatePolicy.developer(), RuntimePermissions.denyAll(), PermissionCheckMode.RUNTIME,
                ExecutionProfile.serverJit(), Set.of(), Map.of(),
                new ByteArrayInputStream(new byte[0]), out, err).exitStatus();
    }

    private void check(String program, int status, List<String> output, List<String> reports) throws Exception {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        int actual = run(program, out, err);
        assertEquals(output, out.toString(StandardCharsets.UTF_8).lines().toList(), err::toString);
        assertEquals(reports, err.toString(StandardCharsets.UTF_8).lines().filter(line -> line.startsWith("actor ")).toList());
        assertEquals(status, actual);
    }

    @Test void anArray() throws Exception {
        check("""
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> {
                      s.a.add(n);
                      set s.a[0] <- s.a[0] + 10;
                    });
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.a.size)) + " " + to_string(self.handle_state(critical-read |s| -> s.a[0])));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("1 11", "2 21"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void objectsInAnArray() throws Exception {
        check("""
                define class Item as
                  pub let int count;
                  pub let Array<int> log = new Array<int>();
                  pub constructor(int count) { self.count = count; }
                  pub hit(mut self)(int by): void { self.count = self.count + by; self.log.add(by); return; }
                end
                define actor Worker as
                  state { let Array<Item> items = new Array<Item>(); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> {
                      if s.items.size == 0 do s.items.add(new Item(100)); fi
                      s.items[0].hit(n);
                      s.items.add(new Item(n));
                    });
                    if n == 2 do throw! new Error("two"); fi
                    val int first = self.handle_state(critical-read |s| -> s.items[0].count);
                    val int hits = self.handle_state(critical-read |s| -> s.items[0].log.size);
                    val int size = self.handle_state(critical-read |s| -> s.items.size);
                    stdio.println(to_string(first) + " " + to_string(hits) + " " + to_string(size));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("101 1 2", "104 2 3"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void aReplacedArray() throws Exception {
        check("""
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.a.add(n); });
                    if n == 2 do
                      self.handle_state(critical-write |s| -> {
                        const mut fresh = new Array<int>();
                        fresh.add(99);
                        set s.a <- take! fresh;
                        s.a.add(98);
                      });
                      throw! new Error("two");
                    fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.a.size)) + " " + to_string(self.handle_state(critical-read |s| -> s.a[0])));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("1 1", "2 1"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void whatAnAwaitCommitted() throws Exception {
        check("""
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.a.add(n); });
                    await process.sleep_async(1);
                    self.handle_state(critical-write |s| -> { s.a.add(n); set s.a[0] <- 7; });
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.a.size)) + " " + to_string(self.handle_state(critical-read |s| -> s.a[0])));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  w.send(2); await process.sleep_async(150); w.send(3); await process.sleep_async(150);
                  return 0;
                }
                """, 0, List.of("3 7"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void aMap() throws Exception {
        check("""
                define actor Worker as
                  state { let Map<String,int> m = ~("a" => 1, "b" => 2); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.m.set("a", n * 10); s.m.set("k" + to_string(n), n); });
                    if n == 2 do
                      self.handle_state(critical-write |s| -> { val gone = s.m.delete("b"); });
                      throw! new Error("two");
                    fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.m.size)) + " " + to_string(self.handle_state(critical-read |s| -> s.m["a"] + s.m["b"])));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("3 12", "4 32"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void invertedRows() throws Exception {
        check("""
                define inverted class Particle as
                  pub let int x;
                  pub let String tag;
                  pub constructor(int x, String tag) { self.x = x; self.tag = tag; }
                  pub step(mut self)(int dt): void { self.x = self.x + dt; self.tag = self.tag + "+"; return; }
                end
                define actor Worker as
                  state { let InvertedArray<Particle> ps = new InvertedArray<Particle>(); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> {
                      for (let int i = 0; i < 20; i++) { s.ps.push(new Particle(i, "p")); }
                      s.ps[0].step(n);
                    });
                    if n == 2 do
                      self.handle_state(critical-write |s| -> { while s.ps.size > 0 do s.ps.erase_swap(0); done });
                      self.handle_state(critical-write |s| -> { s.ps.push(new Particle(5, "new")); });
                      throw! new Error("two");
                    fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.ps.size)) + " " + to_string(self.handle_state(critical-read |s| -> s.ps[0].x)) + self.handle_state(critical-read |s| -> s.ps[0].tag));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("20 1p+", "40 4p++"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void anObject() throws Exception {
        check("""
                define class Box as
                  pub let int n = 0;
                  pub let Array<int> inner = new Array<int>();
                  pub constructor() { }
                  pub put(mut self)(int v): void { self.n = self.n + v; self.inner.add(v); return; }
                end
                define actor Worker as
                  state { let Box box = new Box(); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> { s.box.put(n); });
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(to_string(self.handle_state(critical-read |s| -> s.box.n)) + " " + to_string(self.handle_state(critical-read |s| -> s.box.inner.size)));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("1 1", "4 2"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void manyWritesInOneStep() throws Exception {
        check("""
                define actor Worker as
                  state { let Array<int> a = new Array<int>(); }
                  receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    self.handle_state(critical-write |s| -> {
                      if s.a.size == 0 do for (let int i = 0; i < 8; i++) { s.a.add(i); } fi
                      for (let int i = 0; i < 20000; i++) { set s.a[i % 8] <- s.a[i % 8] + 1; }
                    });
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(self.handle_state(critical-read |s| -> s.a[3]));
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(1500);
                  return 0;
                }
                """, 0, List.of("2503", "5003"), List.of("actor Worker restarted after a failure: two"));
    }

    @Test void aChannelStillEndsIt() throws Exception {
        check("""
                define actor Worker as
                  state { let Channel<int> ch = Channel.new<int>(4); let int seen = 0; }
                  susp receive(ActorMail<int> mail): void using state.read, state.write {
                    val int n = mail.value;
                    if n == 2 do throw! new Error("two"); fi
                    stdio.println(n);
                  }
                end
                pub susp fnc main(): int {
                  val w = spawn Worker();
                  for (let int i = 1; i <= 3; set i <- i + 1) { w.send(i); }
                  await process.sleep_async(300);
                  return 0;
                }
                """, 0, List.of("1"), List.of("actor Worker ended after a failure: two"));
    }
}
