package dev.oreslang.nodes;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.dsl.NodeChild;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.FrameSlotKind;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.ExplodeLoop;
import com.oracle.truffle.api.nodes.LoopNode;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.nodes.SlowPathException;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import dev.oreslang.OresLanguage;

/**
 * Truffle nodes for scalar loops and the plain functions they call.
 *
 * <p>Unlike the evaluator, which sits behind a {@code TruffleBoundary}, these
 * nodes keep locals in the frame, so Graal can compile them. They only decide
 * the common cases of integer, float and bool operations. Every other case goes
 * to {@link Semantics}, which is the evaluator itself, so results and failures
 * have one definition. {@link ScalarLoopCompiler} decides which source loops
 * may use these nodes.</p>
 */
final class ScalarNodes {
    private ScalarNodes() { }

    /** The evaluator's own rules, used for every case not decided inline. */
    interface Semantics {
        /** A source operator, or a two-argument {@code Integer} operation by name. */
        Object binary(String operator, Object left, Object right);
        Object unary(String operator, Object value);
        boolean truth(Object value);
        /** Apply the declared return type exactly as an interpreted call does. */
        Object checkReturn(dev.oreslang.ast.Ast.FunctionDecl function, Object value);
        RuntimeException failedIn(dev.oreslang.ast.Ast.FunctionDecl function, RuntimeException failure);
    }

    /** Leaves an inline integer operation for the evaluator's rule. */
    @SuppressWarnings("serial")
    static final class SlowPath extends SlowPathException {
        static final SlowPath INSTANCE = new SlowPath();
        private SlowPath() { }
    }

    // How a statement finished. RETURN leaves its value in the return slot.
    static final int NORMAL = 0;
    static final int BREAK = 1;
    static final int CONTINUE = 2;
    static final int RETURN = 3;
    /** Chunk outcome only: the next back-edge belongs to the scheduler. */
    static final int MORE = 4;

    abstract static class Expr extends Node {
        abstract Object executeGeneric(VirtualFrame frame);

        long executeLong(VirtualFrame frame) throws UnexpectedResultException {
            Object value = executeGeneric(frame);
            if (value instanceof Long number) return number;
            throw new UnexpectedResultException(value);
        }

        double executeDouble(VirtualFrame frame) throws UnexpectedResultException {
            Object value = executeGeneric(frame);
            if (value instanceof Double number) return number;
            throw new UnexpectedResultException(value);
        }

        boolean executeBoolean(VirtualFrame frame) throws UnexpectedResultException {
            Object value = executeGeneric(frame);
            if (value instanceof Boolean bool) return bool;
            throw new UnexpectedResultException(value);
        }

        final boolean executeTruth(VirtualFrame frame, Semantics semantics) {
            try {
                return executeBoolean(frame);
            } catch (UnexpectedResultException other) {
                return semantics.truth(other.getResult());
            }
        }
    }

    static final class Literal extends Expr {
        private final Object value;
        Literal(Object value) { this.value = value; }
        @Override Object executeGeneric(VirtualFrame frame) { return value; }
    }

    abstract static class ReadLocal extends Expr {
        final int slot;
        ReadLocal(int slot) { this.slot = slot; }

        @Specialization(guards = "frame.isLong(slot)")
        long readLong(VirtualFrame frame) { return frame.getLong(slot); }

        @Specialization(guards = "frame.isDouble(slot)")
        double readDouble(VirtualFrame frame) { return frame.getDouble(slot); }

        @Specialization(guards = "frame.isBoolean(slot)")
        boolean readBoolean(VirtualFrame frame) { return frame.getBoolean(slot); }

        @Specialization(replaces = {"readLong", "readDouble", "readBoolean"})
        Object readAny(VirtualFrame frame) {
            if (!frame.isObject(slot)) {
                // Reached only while old primitive values are still in the frame.
                Object value = frame.getValue(slot);
                frame.setObject(slot, value);
                return value;
            }
            return frame.getObject(slot);
        }
    }

    /** Stores a local and returns the stored value, as an assignment does. */
    @NodeChild(value = "value", type = Expr.class)
    abstract static class WriteLocal extends Expr {
        final int slot;
        WriteLocal(int slot) { this.slot = slot; }

        @Specialization(guards = "holds(frame, LONG)")
        long writeLong(VirtualFrame frame, long value) {
            frame.setLong(slot, value);
            return value;
        }

        @Specialization(guards = "holds(frame, DOUBLE)")
        double writeDouble(VirtualFrame frame, double value) {
            frame.setDouble(slot, value);
            return value;
        }

        @Specialization(guards = "holds(frame, BOOLEAN)")
        boolean writeBoolean(VirtualFrame frame, boolean value) {
            frame.setBoolean(slot, value);
            return value;
        }

        @Specialization(replaces = {"writeLong", "writeDouble", "writeBoolean"})
        Object writeAny(VirtualFrame frame, Object value) {
            FrameDescriptor descriptor = frame.getFrameDescriptor();
            if (descriptor.getSlotKind(slot) != FrameSlotKind.Object) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                descriptor.setSlotKind(slot, FrameSlotKind.Object);
            }
            frame.setObject(slot, value);
            return value;
        }

        static final FrameSlotKind LONG = FrameSlotKind.Long;
        static final FrameSlotKind DOUBLE = FrameSlotKind.Double;
        static final FrameSlotKind BOOLEAN = FrameSlotKind.Boolean;

        final boolean holds(VirtualFrame frame, FrameSlotKind kind) {
            return claim(frame.getFrameDescriptor(), slot, kind);
        }
    }

    private static boolean claim(FrameDescriptor descriptor, int slot, FrameSlotKind kind) {
        FrameSlotKind current = descriptor.getSlotKind(slot);
        if (current == kind) return true;
        if (current == FrameSlotKind.Illegal) {
            CompilerDirectives.transferToInterpreterAndInvalidate();
            descriptor.setSlotKind(slot, kind);
            return true;
        }
        return false;
    }

    /** Store an incoming argument or captured binding in its frame slot. */
    private static void store(VirtualFrame frame, int slot, Object value) {
        FrameDescriptor descriptor = frame.getFrameDescriptor();
        if (value instanceof Long number && claim(descriptor, slot, FrameSlotKind.Long)) {
            frame.setLong(slot, number);
        } else if (value instanceof Double number && claim(descriptor, slot, FrameSlotKind.Double)) {
            frame.setDouble(slot, number);
        } else if (value instanceof Boolean bool && claim(descriptor, slot, FrameSlotKind.Boolean)) {
            frame.setBoolean(slot, bool);
        } else {
            if (descriptor.getSlotKind(slot) != FrameSlotKind.Object) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                descriptor.setSlotKind(slot, FrameSlotKind.Object);
            }
            frame.setObject(slot, value);
        }
    }

    /** {@code + - * / %}, the bit operators, the shifts and the two-argument {@code Integer} operations. */
    @NodeChild(value = "left", type = Expr.class)
    @NodeChild(value = "right", type = Expr.class)
    abstract static class Arithmetic extends Expr {
        private final Semantics semantics;
        private final String operator;
        private final boolean checked;
        final boolean floats;
        final boolean divides;
        final boolean mixes;

        Arithmetic(Semantics semantics, String operator, boolean checked) {
            this.semantics = semantics;
            this.operator = operator;
            this.checked = checked;
            this.divides = operator.equals("/");
            this.mixes = switch (operator) {
                case "+", "-", "*", "/" -> true;
                default -> false;
            };
            this.floats = switch (operator) {
                case "+", "-", "*", "/", "%" -> true;
                default -> false;
            };
        }

        @Specialization(guards = "divides")
        double quotients(long left, long right) { return quotient(left, right); }

        @Specialization(guards = "!divides", rewriteOn = SlowPath.class)
        long longs(long left, long right) throws SlowPath { return integer(operator, checked, left, right); }

        @Specialization(guards = "floats")
        double doubles(double left, double right) { return floating(operator, left, right); }

        /** An int next to a double converts to the nearest double. */
        @Specialization(guards = "mixes")
        double longAndDouble(long left, double right) { return floating(operator, left, right); }

        @Specialization(guards = "mixes")
        double doubleAndLong(double left, long right) { return floating(operator, left, right); }

        @Specialization(replaces = {"quotients", "longs", "doubles", "longAndDouble", "doubleAndLong"})
        Object any(Object left, Object right) {
            if (left instanceof Long a && right instanceof Long b) {
                if (divides) return quotient(a, b);
                try {
                    return integer(operator, checked, a, b);
                } catch (SlowPath evaluatorRule) {
                    // Overflow, division by zero, a bad shift distance or an
                    // operator whose integer result is not an integer.
                }
            } else if (floats && left instanceof Double a && right instanceof Double b) {
                return doubles(a, b);
            } else if (mixes && left instanceof Long a && right instanceof Double b) {
                return longAndDouble(a, b);
            } else if (mixes && left instanceof Double a && right instanceof Long b) {
                return doubleAndLong(a, b);
            }
            return semantics.binary(operator, left, right);
        }
    }

    /** {@code /} on two integers is a double: 1 / 0 is infinity and 0 / 0 is NaN. */
    static double quotient(long left, long right) { return (double) left / (double) right; }

    /** Integer operators except {@code /}, and two-argument {@code Integer} operations; the evaluator decides the rest. */
    static long integer(String operator, boolean checked, long left, long right) throws SlowPath {
        switch (operator) {
            case "+": {
                long sum = left + right;
                if (checked && ((left ^ sum) & (right ^ sum)) < 0) throw SlowPath.INSTANCE;
                return sum;
            }
            case "-": {
                long difference = left - right;
                if (checked && ((left ^ right) & (left ^ difference)) < 0) throw SlowPath.INSTANCE;
                return difference;
            }
            case "*": {
                long product = left * right;
                if (checked && Math.multiplyHigh(left, right) != product >> 63) throw SlowPath.INSTANCE;
                return product;
            }
            case "%":
                if (right == 0) throw SlowPath.INSTANCE;
                return left % right;
            case "rem":
                if (right == 0) throw SlowPath.INSTANCE;
                return left % right;
            case "mod": {
                if (right == 0) throw SlowPath.INSTANCE;
                long remainder = left % right;
                return remainder >= 0 ? remainder : right > 0 ? remainder + right : remainder - right;
            }
            case "div_trunc":
                if (right == 0 || (left == Long.MIN_VALUE && right == -1)) throw SlowPath.INSTANCE;
                return left / right;
            case "bit_xor": return left ^ right;
            case "&": return left & right;
            case "|": return left | right;
            case "^^": return left ^ right;
            case "<<<", ">>>", "ashr":
                if (right < 0 || right > 63) throw SlowPath.INSTANCE;
                return operator.equals("<<<") ? left << right
                        : operator.equals(">>>") ? left >>> right : left >> right;
            default: throw SlowPath.INSTANCE;
        }
    }

    static double floating(String operator, double left, double right) {
        return switch (operator) {
            case "+" -> left + right;
            case "-" -> left - right;
            case "*" -> left * right;
            case "/" -> left / right;
            case "%" -> left % right;
            default -> throw CompilerDirectives.shouldNotReachHere();
        };
    }

    static boolean compare(String operator, long left, long right) {
        return switch (operator) {
            case "<" -> left < right;
            case "<=" -> left <= right;
            case ">" -> left > right;
            case ">=" -> left >= right;
            case "eq", "==" -> left == right;
            case "neq", "!=" -> left != right;
            default -> throw CompilerDirectives.shouldNotReachHere();
        };
    }

    static boolean compare(String operator, double left, double right) {
        return switch (operator) {
            case "<" -> left < right;
            case "<=" -> left <= right;
            case ">" -> left > right;
            case ">=" -> left >= right;
            case "eq", "==" -> left == right;
            case "neq", "!=" -> left != right;
            default -> throw CompilerDirectives.shouldNotReachHere();
        };
    }

    /** Equality and ordering. */
    @NodeChild(value = "left", type = Expr.class)
    @NodeChild(value = "right", type = Expr.class)
    abstract static class Compare extends Expr {
        private final Semantics semantics;
        private final String operator;
        final boolean equality;

        Compare(Semantics semantics, String operator) {
            this.semantics = semantics;
            this.operator = operator;
            this.equality = switch (operator) {
                case "eq", "==", "neq", "!=" -> true;
                default -> false;
            };
        }

        @Specialization
        boolean longs(long left, long right) { return compare(operator, left, right); }

        @Specialization
        boolean doubles(double left, double right) { return compare(operator, left, right); }

        @Specialization(guards = "equality")
        boolean booleans(boolean left, boolean right) {
            return (left == right) == (operator.equals("eq") || operator.equals("=="));
        }

        @Specialization(replaces = {"longs", "doubles", "booleans"})
        Object any(Object left, Object right) {
            if (left instanceof Long a && right instanceof Long b) return longs(a, b);
            if (left instanceof Double a && right instanceof Double b) return doubles(a, b);
            return semantics.binary(operator, left, right);
        }
    }

    @NodeChild(value = "value", type = Expr.class)
    abstract static class Unary extends Expr {
        private final Semantics semantics;
        private final String operator;
        final boolean negation;
        final boolean not;
        /** For the check of a sized result: the type's smallest and largest value. */
        final boolean sized;
        final long low;
        final long high;

        Unary(Semantics semantics, String operator) {
            this.semantics = semantics;
            this.operator = operator;
            this.negation = operator.equals("-");
            this.not = operator.equals("!");
            String type = dev.oreslang.types.IntegerWidths.resultType(operator);
            this.sized = type != null;
            boolean signed = sized && type.startsWith("i");
            int bits = sized ? Integer.parseInt(type.substring(1)) - 1 : 0;
            long half = bits == 63 ? Long.MAX_VALUE : (1L << bits) - 1;
            this.low = signed ? -half - 1 : 0;
            this.high = signed || bits == 63 ? half : 2 * half + 1;
        }

        @Specialization(guards = {"sized", "value >= low", "value <= high"})
        long inRange(long value) { return value; }

        @Specialization(guards = {"negation", "value != MIN"})
        long negate(long value) { return -value; }

        @Specialization(guards = "negation")
        double negate(double value) { return -value; }

        @Specialization(guards = "not")
        boolean invert(boolean value) { return !value; }

        @Specialization(replaces = {"inRange", "negate", "invert"})
        Object any(Object value) { return semantics.unary(operator, value); }

        static final long MIN = Long.MIN_VALUE;
    }

    static final class Logical extends Expr {
        private final Semantics semantics;
        private final boolean and;
        @Child private Expr left;
        @Child private Expr right;

        Logical(Semantics semantics, boolean and, Expr left, Expr right) {
            this.semantics = semantics;
            this.and = and;
            this.left = left;
            this.right = right;
        }

        @Override boolean executeBoolean(VirtualFrame frame) {
            return and
                    ? left.executeTruth(frame, semantics) && right.executeTruth(frame, semantics)
                    : left.executeTruth(frame, semantics) || right.executeTruth(frame, semantics);
        }

        @Override Object executeGeneric(VirtualFrame frame) { return executeBoolean(frame); }
    }

    static final class Conditional extends Expr {
        private final Semantics semantics;
        @Child private Expr condition;
        @Child private Expr whenTrue;
        @Child private Expr whenFalse;

        Conditional(Semantics semantics, Expr condition, Expr whenTrue, Expr whenFalse) {
            this.semantics = semantics;
            this.condition = condition;
            this.whenTrue = whenTrue;
            this.whenFalse = whenFalse;
        }

        @Override Object executeGeneric(VirtualFrame frame) {
            return condition.executeTruth(frame, semantics)
                    ? whenTrue.executeGeneric(frame) : whenFalse.executeGeneric(frame);
        }
    }

    static final class Call extends Expr {
        @Children private final Expr[] arguments;
        @Child private DirectCallNode target;

        Call(CallTarget target, Expr[] arguments) {
            this.arguments = arguments;
            this.target = DirectCallNode.create(target);
        }

        @Override @ExplodeLoop
        Object executeGeneric(VirtualFrame frame) {
            Object[] values = new Object[arguments.length];
            for (int i = 0; i < arguments.length; i++) values[i] = arguments[i].executeGeneric(frame);
            return target.call(values);
        }
    }

    abstract static class Stmt extends Node {
        abstract int execute(VirtualFrame frame);
    }

    static final class Evaluate extends Stmt {
        @Child private Expr expression;
        Evaluate(Expr expression) { this.expression = expression; }
        @Override int execute(VirtualFrame frame) {
            expression.executeGeneric(frame);
            return NORMAL;
        }
    }

    static final class Jump extends Stmt {
        private final int outcome;
        Jump(int outcome) { this.outcome = outcome; }
        @Override int execute(VirtualFrame frame) { return outcome; }
    }

    static final class Return extends Stmt {
        private final int returnSlot;
        private final Semantics semantics;
        /** Null when the interpreter would not check here: loops and tail calls. */
        private final dev.oreslang.ast.Ast.FunctionDecl checkedBy;
        @Child private Expr value;

        Return(int returnSlot, Expr value, Semantics semantics, dev.oreslang.ast.Ast.FunctionDecl checkedBy) {
            this.returnSlot = returnSlot;
            this.value = value;
            this.semantics = semantics;
            this.checkedBy = checkedBy;
        }

        @Override int execute(VirtualFrame frame) {
            Object result = value == null ? null : value.executeGeneric(frame);
            frame.setObject(returnSlot, checkedBy == null ? result
                    : new Unchecked(result));
            return RETURN;
        }
    }

    /** A returned value whose declared type is still to be applied. */
    private static final class Unchecked {
        private final Object value;
        private Unchecked(Object value) { this.value = value; }
    }

    static final class Block extends Stmt {
        @Children private final Stmt[] statements;
        Block(Stmt[] statements) { this.statements = statements; }

        @Override @ExplodeLoop
        int execute(VirtualFrame frame) {
            for (Stmt statement : statements) {
                int outcome = statement.execute(frame);
                if (outcome != NORMAL) return outcome;
            }
            return NORMAL;
        }
    }

    static final class If extends Stmt {
        private final Semantics semantics;
        @Children private final Expr[] conditions;
        @Children private final Stmt[] bodies;
        @Child private Stmt otherwise;

        If(Semantics semantics, Expr[] conditions, Stmt[] bodies, Stmt otherwise) {
            this.semantics = semantics;
            this.conditions = conditions;
            this.bodies = bodies;
            this.otherwise = otherwise;
        }

        @Override @ExplodeLoop
        int execute(VirtualFrame frame) {
            for (int i = 0; i < conditions.length; i++) {
                if (conditions[i].executeTruth(frame, semantics)) return bodies[i].execute(frame);
            }
            return otherwise.execute(frame);
        }
    }

    /** Body of a plain function that neither loops, recurses nor suspends. */
    static final class FunctionRoot extends RootNode {
        private final dev.oreslang.ast.Ast.FunctionDecl function;
        private final Semantics semantics;
        private final int returnSlot;
        private final int parameters;
        private final Class<?> returned;
        @Child private Stmt body;

        FunctionRoot(OresLanguage language, FrameDescriptor frame, Semantics semantics,
                dev.oreslang.ast.Ast.FunctionDecl function, int returnSlot, Class<?> returned, Stmt body) {
            super(language, frame);
            this.semantics = semantics;
            this.function = function;
            this.returnSlot = returnSlot;
            this.parameters = function.parameters().size();
            this.returned = returned;
            this.body = body;
        }

        @Override public String getName() { return function.name(); }
        @Override public String toString() { return getName(); }

        @Override public Object execute(VirtualFrame frame) {
            Object result;
            try {
                load(frame);
                if (body.execute(frame) != RETURN) return null;
                result = frame.getObject(returnSlot);
            } catch (RuntimeException failure) {
                throw semantics.failedIn(function, failure);
            }
            if (!(result instanceof Unchecked unchecked)) return result;
            // The usual case: the value already has the declared scalar type.
            if (returned != null && CompilerDirectives.isExact(unchecked.value, returned)) return unchecked.value;
            return semantics.checkReturn(function, unchecked.value);
        }

        @ExplodeLoop
        private void load(VirtualFrame frame) {
            Object[] arguments = frame.getArguments();
            for (int i = 0; i < parameters; i++) store(frame, i, arguments[i]);
        }
    }

    /**
     * Runs a loop up to its next scheduler check, then hands the bindings back.
     *
     * <p>A compiled loop must not hold an actor's carrier. The scheduler looks at
     * a loop on every 128th back-edge, so a chunk runs only the back-edges before
     * that one. The caller writes the bindings back and lets the ordinary
     * continuation take the checked back-edge, where the task may yield, move to
     * another carrier or be cancelled exactly as an interpreted loop does.</p>
     */
    static final class LoopRoot extends RootNode {
        private final Semantics semantics;
        private final String name;
        private final int returnSlot;
        /** Frame slots of the bindings the loop shares with its environment. */
        @CompilationFinal(dimensions = 1) private final int[] shared;
        @CompilationFinal(dimensions = 1) private final boolean[] assigned;
        @Child private Expr before;
        @Child private Stmt body;
        @Child private Expr update;
        @Child private Expr after;

        LoopRoot(OresLanguage language, FrameDescriptor frame, Semantics semantics, String name,
                int returnSlot, int[] shared, boolean[] assigned,
                Expr before, Stmt body, Expr update, Expr after) {
            super(language, frame);
            this.semantics = semantics;
            this.name = name;
            this.returnSlot = returnSlot;
            this.shared = shared;
            this.assigned = assigned;
            this.before = before;
            this.body = body;
            this.update = update;
            this.after = after;
        }

        @Override public String getName() { return name; }
        @Override public String toString() { return getName(); }

        @Override public Object execute(VirtualFrame frame) {
            Chunk chunk = (Chunk) frame.getArguments()[0];
            load(frame, chunk.values);
            int quiet = 0;
            try {
                while (true) {
                    if (before != null && !before.executeTruth(frame, semantics)) return NORMAL;
                    int outcome = body.execute(frame);
                    if (outcome == BREAK) return NORMAL;
                    if (outcome == RETURN) {
                        chunk.returned = frame.getObject(returnSlot);
                        return RETURN;
                    }
                    if (update != null) update.executeGeneric(frame);
                    if (after != null && !after.executeTruth(frame, semantics)) return NORMAL;
                    if (quiet >= chunk.quietBackedges) return MORE;
                    quiet++;
                }
            } finally {
                // Also on failure: a handler or defer can still read these.
                chunk.completedBackedges = quiet;
                save(frame, chunk.values);
                LoopNode.reportLoopCount(this, quiet + 1);
            }
        }

        @ExplodeLoop
        private void load(VirtualFrame frame, Object[] values) {
            for (int i = 0; i < shared.length; i++) store(frame, shared[i], values[i]);
        }

        @ExplodeLoop
        private void save(VirtualFrame frame, Object[] values) {
            for (int i = 0; i < shared.length; i++) {
                if (assigned[i]) values[i] = frame.getValue(shared[i]);
            }
        }
    }

    /** One bounded run of a loop: bindings in, bindings and outcome out. */
    static final class Chunk {
        final Object[] values;
        final int quietBackedges;
        int completedBackedges;
        Object returned;

        Chunk(Object[] values, int quietBackedges) {
            this.values = values;
            this.quietBackedges = quietBackedges;
        }
    }
}
