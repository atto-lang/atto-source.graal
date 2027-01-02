package dev.oreslang.compiler;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;

/**
 * Source lowering for the broker-owned durable Counter profile. The validator
 * admits exactly one guarded increment. The broker passes scalar copies while
 * holding its exclusive turn and retains responsibility for publication.
 */
public final class DurableCounterTruffleV1 extends RootNode {
    private static final long MAXIMUM = 1_000_000_000L;
    private final String field;

    private DurableCounterTruffleV1(String field) {
        super(null);
        this.field = field;
    }

    /** Reject unsupported programs before constructing a callable guest. */
    public static CallTarget compile(String source) {
        return new DurableCounterTruffleV1(DurableCounterSourceV1.validatedField(source)).getCallTarget();
    }

    @Override public String getName() {
        return "Counter." + field + ".receive";
    }

    /** Broker ABI v1 takes three signed i64 values and returns -1 for refusal. */
    @Override public Object execute(VirtualFrame frame) {
        Object[] args = frame.getArguments();
        if (args.length != 3 || !(args[0] instanceof Long state) ||
                !(args[1] instanceof Long op) || !(args[2] instanceof Long delta)) {
            throw new IllegalArgumentException("E_DURABLE_COUNTER_ACTOR_ABI");
        }
        if (state < 0 || state > MAXIMUM) return -1L;
        if (op == 2) return delta == 0 ? state : -1L;
        if (op != 1 || delta <= 0 || delta > MAXIMUM - state) return -1L;
        return state + delta;
    }
}
