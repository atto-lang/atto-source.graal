package dev.oreslang.nodes;

import com.oracle.truffle.api.exception.AbstractTruffleException;
import dev.oreslang.runtime.GuestErrorValue;
import dev.oreslang.runtime.GuestOrdinaryThrow;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class CheckedOverflowBoundaryTest {
    @Test void classifyOnlyTypedOverflowAndOneSchedulerWrapper() {
        var signal = GuestOrdinaryThrow.signal(GuestErrorValue.arithmeticOverflow());
        var wrapped = new CompletionException(signal);
        for (RuntimeException failure : new RuntimeException[]{signal, wrapped}) {
            var result = OresEvalRootNode.classifyOverflow(failure);
            assertInstanceOf(AbstractTruffleException.class, result);
            assertEquals("ORES_I64_OVERFLOW", result.getMessage());
        }
        for (RuntimeException other : new RuntimeException[]{
                new CompletionException(wrapped), new ArithmeticException("ORES_I64_OVERFLOW"),
                GuestOrdinaryThrow.signal(GuestErrorValue.divisionByZero()),
                GuestOrdinaryThrow.signal(GuestErrorValue.baseError("ORES_I64_OVERFLOW"))}) {
            assertSame(other, OresEvalRootNode.classifyOverflow(other));
        }
    }

    @Test void preserveCompetingFailures() {
        var signal = GuestOrdinaryThrow.signal(GuestErrorValue.arithmeticOverflow());
        var wrapped = new CompletionException(signal);
        wrapped.addSuppressed(new IllegalStateException("cleanup"));
        assertSame(wrapped, OresEvalRootNode.classifyOverflow(wrapped));
        signal.addSuppressed(new IllegalStateException("cleanup"));
        assertSame(signal, OresEvalRootNode.classifyOverflow(signal));
        var fresh = new CompletionException(signal);
        assertSame(fresh, OresEvalRootNode.classifyOverflow(fresh));
    }
}
