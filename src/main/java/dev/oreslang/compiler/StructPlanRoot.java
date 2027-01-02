package dev.oreslang.compiler;

import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.ExplodeLoop;
import com.oracle.truffle.api.nodes.RootNode;
import dev.oreslang.parser.ClosedStructLowering;

/**
 * Opt-in Truffle call target for a closed, nonescaping struct entry point.
 * Accepts only compiler-checked source. The normal language entry continues
 * through the parser, ownership checker and scheduler.
 */
public class StructPlanRoot extends RootNode {
    @CompilationFinal(dimensions = 1)
    private final ClosedStructLowering.Step[] steps;
    private final int result;

    public StructPlanRoot(String source) {
        this(null, source);
    }

    protected StructPlanRoot(com.oracle.truffle.api.TruffleLanguage<?> language, String source) {
        super(language);
        var plan = ClosedStructLowering.compile(source);
        steps = plan.steps().toArray(ClosedStructLowering.Step[]::new);
        result = plan.result();
    }

    @Override public Object execute(VirtualFrame frame) {
        long[] slots = new long[steps.length];
        if (steps.length <= 32) {
            small(slots);
        } else {
            // Avoid growing the optimizer graph with the source budget.
            for (int i = 0; i < steps.length; i++) slots[i] = evaluate(steps[i], slots);
        }
        return slots[result];
    }

    @ExplodeLoop
    private void small(long[] slots) {
        for (int i = 0; i < steps.length; i++) slots[i] = evaluate(steps[i], slots);
    }

    private static long evaluate(ClosedStructLowering.Step step, long[] slots) {
        return switch (step.op()) {
            case "literal" -> step.literal();
            case "+" -> Math.addExact(slots[step.left()], slots[step.right()]);
            case "-" -> Math.subtractExact(slots[step.left()], slots[step.right()]);
            case "*" -> Math.multiplyExact(slots[step.left()], slots[step.right()]);
            default -> throw new IllegalStateException("invalid struct step");
        };
    }
}
