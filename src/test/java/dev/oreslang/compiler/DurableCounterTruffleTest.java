package dev.oreslang.compiler;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.RootCallTarget;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DurableCounterTruffleTest {
    private static final String SOURCE = """
        define durable actor Counter as
          state {
            let int count: 0;
          }
          receive(ActorMail<int> mail): void using state.write {
            self.handle_state(critical-write |s| -> { set s.count += mail.value; });
          }
        end
        """;

    @Test void runRealGuestWithBoundedArithmetic() {
        CallTarget turn = DurableCounterTruffleV1.compile(SOURCE);
        assertInstanceOf(DurableCounterTruffleV1.class, ((RootCallTarget)turn).getRootNode());
        System.out.println("Truffle runtime " + Truffle.getRuntime().getName());
        long max = 1_000_000_000L;
        for (long s : new long[]{Long.MIN_VALUE, -1, 0, 100, max-1, max, max+1, Long.MAX_VALUE})
            for (long op : new long[]{0, 1, 2, 3})
                for (long d : new long[]{Long.MIN_VALUE, -1, 0, 1, 42, max, max+1, Long.MAX_VALUE}) {
                    long expected = -1;
                    if (0 <= s && s <= max) {
                        if (op == 2 && d == 0) expected = s;
                        if (op == 1 && d > 0 && d <= max && s + d <= max) expected = s + d;
                    }
                    assertEquals(Long.valueOf(expected), turn.call(s, op, d));
                }
        assertThrows(IllegalArgumentException.class, () -> turn.call(0L, 1L));
        assertThrows(IllegalArgumentException.class, () -> turn.call(0L, 1L, 1.0));
    }

    @Test void typedBrokerStateAndExplicitSetRemainDistinct() {
        String typed = """
            define durable actor Counter as
              state { let int count = 0; }
              receive(ActorMail<int> mail) -> void {
                self.handle_state(critical-write |s| -> { s.count = s.count + mail.value; });
              }
            end
            """;
        for (String name : new String[]{"count", "balance"}) {
            CallTarget broker = DurableCounterTruffleV1.compile(typed.replace("count", name));
            CallTarget block = DurableCounterTruffleV1.compile(SOURCE.replace("count", name));
            assertEquals("Counter." + name + ".receive", ((RootCallTarget)broker).getRootNode().getName());
            for (long state : new long[]{0, 99, 999999999, 1000000000})
                for (long delta : new long[]{-1, 0, 1, Long.MAX_VALUE}) {
                    long op = delta == 0 ? 2L : 1L;
                    assertEquals(block.call(state,op,delta),broker.call(state,op,delta));
                }
        }
        for (String bad : new String[]{
                typed.replace("count = 0", "count: 0"),
                typed.replace("-> void", ": void using state.write"),
                typed.replace("critical-write", "critical-read"),
                typed.replace("s.count", "self.count"),
                typed.replace("0; }", "0; let int balance = 0; }"),
                SOURCE.replace("count: 0", "count = 0")})
            assertThrows(IllegalArgumentException.class, () -> DurableCounterTruffleV1.compile(bad), bad);
    }

    @Test void noCallTargetForAnInvalidGuard() {
        assertThrows(IllegalArgumentException.class,
                () -> DurableCounterTruffleV1.compile(SOURCE.replace("s.count", "self.count")));
        assertThrows(IllegalArgumentException.class,
                () -> DurableCounterTruffleV1.compile(SOURCE.replace("critical-write", "critical-read")));
    }
}
