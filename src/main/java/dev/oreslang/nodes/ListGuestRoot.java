package dev.oreslang.nodes;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.FrameSlotKind;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.LoopNode;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RepeatingNode;
import com.oracle.truffle.api.nodes.RootNode;
import dev.oreslang.parser.ListPlan;
import dev.oreslang.parser.ListPlan.*;
import java.util.List;

/** A standalone Truffle target for one checked list guest. No evaluator fallback. */
public final class ListGuestRoot extends RootNode {
    private final int slots;
    @Child private Block body;

    private static final int STATE = 0;

    private static FrameDescriptor descriptor() {
        var builder = FrameDescriptor.newBuilder();
        builder.addSlot(FrameSlotKind.Object, "list-guest", null);
        return builder.build();
    }

    private ListGuestRoot(ListPlan plan) {
        super(null, descriptor());
        slots = plan.slots();
        body = new Block(plan.steps());
    }

    public static CallTarget compile(ListPlan plan) {
        ListGuestRoot root = new ListGuestRoot(plan);
        return root.getCallTarget();
    }

    @Override public Object execute(VirtualFrame frame) {
        ListGuestFrame state = new ListGuestFrame(slots);
        frame.setObject(STATE, state);
        body.execute(frame, state);
        if (state.status < 0) throw new IllegalStateException("missing guest result");
        return state.status;
    }

    private abstract static class Step extends Node {
        abstract void execute(VirtualFrame frame, ListGuestFrame state);
    }

    private static final class Block extends Step {
        @Children private final Step[] steps;
        Block(List<Op> ops) {
            steps = new Step[ops.size()];
            for (int i = 0; i < steps.length; ++i) {
                steps[i] = switch (ops.get(i)) {
                    case Loop l -> new Generator(l);
                    case Guard g -> new Filter(g);
                    default -> new Operation(ops.get(i));
                };
            }
        }
        @Override void execute(VirtualFrame frame, ListGuestFrame state) {
            for (Step step : steps) step.execute(frame, state);
        }
    }

    private static final class Operation extends Step {
        private final Op op;
        Operation(Op op) { this.op = op; }
        @Override void execute(VirtualFrame frame, ListGuestFrame state) { state.execute(op); }
    }

    private static final class Filter extends Step {
        private final int predicate;
        @Child private Block body;
        Filter(Guard g) {
            predicate = g.predicate().id();
            body = new Block(g.body());
        }
        @Override void execute(VirtualFrame frame, ListGuestFrame state) {
            if (state.keep(predicate)) body.execute(frame, state);
        }
    }

    private static final class Generator extends Step {
        private final int binder;
        @Child private LoopNode loop;
        Generator(Loop l) {
            binder = l.binder().id();
            loop = Truffle.getRuntime().createLoopNode(new Pull(l));
        }

        @Override void execute(VirtualFrame frame, ListGuestFrame state) {
            state.begin(binder);
            loop.execute(frame);
        }
    }

    private static final class Pull extends Node implements RepeatingNode {
        private final int source;
        private final int binder;
        @Child private Block body;
        Pull(Loop l) {
            source = l.source().id();
            binder = l.binder().id();
            body = new Block(l.body());
        }
        @Override public boolean executeRepeating(VirtualFrame frame) {
            ListGuestFrame state = (ListGuestFrame) frame.getValue(STATE);
            if (!state.advance(source, binder)) return false;
            body.execute(frame, state);
            return true;
        }
    }
}
