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

    @Test void noCallTargetForAnInvalidGuard() {
        assertThrows(IllegalArgumentException.class,
                () -> DurableCounterTruffleV1.compile(SOURCE.replace("s.count", "self.count")));
        assertThrows(IllegalArgumentException.class,
                () -> DurableCounterTruffleV1.compile(SOURCE.replace("critical-write", "critical-read")));
    }
}
