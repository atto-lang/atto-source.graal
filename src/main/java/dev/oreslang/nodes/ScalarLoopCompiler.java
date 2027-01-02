package dev.oreslang.nodes;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.FrameSlotKind;
import dev.oreslang.OresLanguage;
import dev.oreslang.ast.Ast;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Translates a checked source loop into {@link ScalarNodes}, or declines it.
 *
 * <p>Accepted: scalar literals and local bindings, assignment to {@code let}
 * bindings, arithmetic and {@code Integer} operations, comparison, logic, {@code if}, {@code break},
 * {@code continue}, {@code return}, and direct calls to plain functions built
 * from the same parts. Everything else, including nested loops, awaits, closures,
 * fields, collections, defers and method calls, is declined as a whole and stays
 * with the evaluator. Translation has no side effects on the running program.</p>
 */
final class ScalarLoopCompiler {
    /** Name resolution at the loop, answered by the evaluator. */
    interface Names {
        /** Kind of the binding visible at the loop, or null when there is none. */
        Ast.BindingKind binding(String name);
        /** The plain function a direct call selects, or null when it is anything else. */
        Ast.FunctionDecl loopCall(Ast.CallExpr call);
        /** The same question for a call written inside {@code caller}. */
        Ast.FunctionDecl nestedCall(Ast.FunctionDecl caller, Ast.CallExpr call);
        /**
         * The operation when a call names one of the built-in {@code Integer}
         * operations rem, mod, div_trunc or bit_xor; otherwise null. {@code caller}
         * is null for a call written in the loop itself.
         */
        String integerOperation(Ast.FunctionDecl caller, Ast.CallExpr call);
        /** Exact value class of a scalar type; Object when only the evaluator can check it; null when not scalar. */
        Class<?> scalar(Ast.TypeRef type);
    }

    /** A translated loop. {@code callDepth} counts the guest frames it may need. */
    record Loop(CallTarget target, String[] names, boolean[] assigned, int callDepth) { }

    private record Function(CallTarget target, int callDepth) { }
    private record Local(int slot, Ast.BindingKind kind) { }

    @SuppressWarnings("serial")
    private static final class Declined extends RuntimeException {
        private static final Declined INSTANCE = new Declined();
        private Declined() { super("not a scalar loop", null, false, false); }
    }

    private final OresLanguage language;
    private final ScalarNodes.Semantics semantics;
    /** Names at the loop being translated; translation is serialized by the evaluator. */
    private Names names;
    private final boolean checkedArithmetic;
    private final Map<Ast.FunctionDecl, Function> functions = new IdentityHashMap<>();

    ScalarLoopCompiler(OresLanguage language, ScalarNodes.Semantics semantics,
            boolean checkedArithmetic) {
        this.language = language;
        this.semantics = semantics;
        this.checkedArithmetic = checkedArithmetic;
    }

    /** Null when the loop must stay with the evaluator. */
    Loop compile(Names names, String name, Ast.Expr before, List<Ast.Stmt> body, Ast.Expr update, Ast.Expr after) {
        this.names = names;
        try {
            Translation loop = new Translation(null);
            ScalarNodes.Expr head = before == null ? null : loop.expression(before);
            ScalarNodes.Stmt block = loop.block(body);
            ScalarNodes.Expr step = update == null ? null : loop.expression(update);
            ScalarNodes.Expr test = after == null ? null : loop.expression(after);
            int count = loop.shared.size();
            String[] sharedNames = new String[count];
            int[] slots = new int[count];
            boolean[] assigned = new boolean[count];
            for (int i = 0; i < count; i++) {
                Shared shared = loop.shared.get(i);
                sharedNames[i] = shared.name;
                slots[i] = shared.local.slot();
                assigned[i] = shared.assigned;
            }
            var root = new ScalarNodes.LoopRoot(language, loop.frame.build(), semantics, name,
                    loop.returnSlot, slots, assigned, head, block, step, test);
            return new Loop(root.getCallTarget(), sharedNames, assigned, loop.callDepth);
        } catch (Declined outside) {
            return null;
        } finally {
            this.names = null;
        }
    }

    private Function function(Ast.FunctionDecl declaration) {
        Function known = functions.get(declaration);
        if (known != null) return known;
        Class<?> returned = declaration.returnType().name().equals("void")
                ? Object.class : names.scalar(declaration.returnType());
        if (returned == null) throw Declined.INSTANCE;
        Translation body = new Translation(declaration);
        for (Ast.Param parameter : declaration.parameters()) {
            if (parameter.structural() || names.scalar(parameter.type()) == null) throw Declined.INSTANCE;
            body.define(parameter.name(), parameter.mutable() ? Ast.BindingKind.LET : Ast.BindingKind.VAL);
        }
        ScalarNodes.Stmt block = body.block(declaration.body());
        var root = new ScalarNodes.FunctionRoot(language, body.frame.build(), semantics, declaration,
                body.returnSlot, returned == Object.class ? null : returned, block);
        Function built = new Function(root.getCallTarget(), body.callDepth);
        functions.put(declaration, built);
        return built;
    }

    private static final class Shared {
        private final String name;
        private final Local local;
        private boolean assigned;
        private Shared(String name, Local local) { this.name = name; this.local = local; }
    }

    /** One frame: the loop itself when {@code function} is null, else a function body. */
    private final class Translation {
        private final Ast.FunctionDecl function;
        private final FrameDescriptor.Builder frame = FrameDescriptor.newBuilder();
        private final ArrayList<Map<String, Local>> scopes = new ArrayList<>();
        private final ArrayList<Shared> shared = new ArrayList<>();
        // Parameters occupy the first slots, so this one is added on first use.
        private int returnSlot = -1;
        private int callDepth;

        private Translation(Ast.FunctionDecl function) {
            this.function = function;
            scopes.add(new HashMap<>());
        }

        private Local define(String name, Ast.BindingKind kind) {
            Local local = new Local(frame.addSlot(FrameSlotKind.Illegal, name, null), kind);
            if (scopes.getLast().put(name, local) != null) throw Declined.INSTANCE;
            return local;
        }

        private Local resolve(String name, boolean assign) {
            for (int i = scopes.size() - 1; i >= 0; i--) {
                Local local = scopes.get(i).get(name);
                if (local != null) return writable(local, assign);
            }
            for (Shared outer : shared) {
                if (outer.name.equals(name)) {
                    outer.assigned |= assign;
                    return writable(outer.local, assign);
                }
            }
            // A plain function sees its parameters and locals, never its caller's.
            Ast.BindingKind kind = function == null ? names.binding(name) : null;
            if (kind == null) throw Declined.INSTANCE;
            Shared outer = new Shared(name, new Local(frame.addSlot(FrameSlotKind.Illegal, name, null), kind));
            outer.assigned = assign;
            shared.add(outer);
            return writable(outer.local, assign);
        }

        private Local writable(Local local, boolean assign) {
            if (assign && local.kind() != Ast.BindingKind.LET) throw Declined.INSTANCE;
            return local;
        }

        private boolean isLocal(String name) {
            for (Map<String, Local> scope : scopes) if (scope.containsKey(name)) return true;
            return false;
        }

        private ScalarNodes.Stmt block(List<Ast.Stmt> statements) {
            scopes.add(new HashMap<>());
            try {
                ScalarNodes.Stmt[] nodes = new ScalarNodes.Stmt[statements.size()];
                for (int i = 0; i < nodes.length; i++) nodes[i] = statement(statements.get(i));
                return new ScalarNodes.Block(nodes);
            } finally {
                scopes.removeLast();
            }
        }

        private ScalarNodes.Stmt statement(Ast.Stmt statement) {
            switch (statement) {
                case Ast.BindingStmt binding -> {
                    Ast.TypeRef declared = binding.declaredType();
                    if (declared != null && !declared.name().equals("$infer$")
                            && names.scalar(declared) == null) throw Declined.INSTANCE;
                    // The initializer cannot see the binding it initializes.
                    ScalarNodes.Expr value = expression(binding.initializer());
                    return new ScalarNodes.Evaluate(ScalarNodesFactory.WriteLocalNodeGen.create(
                            define(binding.name(), binding.kind()).slot(), value));
                }
                case Ast.ExprStmt expression -> {
                    return new ScalarNodes.Evaluate(expression(expression.expression()));
                }
                case Ast.BlockStmt block -> { return block(block.body()); }
                case Ast.BreakStmt ignored -> { return jump(ScalarNodes.BREAK); }
                case Ast.ContinueStmt ignored -> { return jump(ScalarNodes.CONTINUE); }
                case Ast.ReturnStmt returned -> { return returning(returned.value()); }
                case Ast.IfStmt choice -> {
                    int count = choice.branches().size();
                    ScalarNodes.Expr[] conditions = new ScalarNodes.Expr[count];
                    ScalarNodes.Stmt[] bodies = new ScalarNodes.Stmt[count];
                    for (int i = 0; i < count; i++) {
                        conditions[i] = expression(choice.branches().get(i).condition());
                        bodies[i] = block(choice.branches().get(i).body());
                    }
                    return new ScalarNodes.If(semantics, conditions, bodies, block(choice.elseBody()));
                }
                default -> throw Declined.INSTANCE;
            }
        }

        private ScalarNodes.Stmt jump(int outcome) {
            if (function != null) throw Declined.INSTANCE;
            return new ScalarNodes.Jump(outcome);
        }

        private ScalarNodes.Stmt returning(Ast.Expr value) {
            if (returnSlot < 0) returnSlot = frame.addSlot(FrameSlotKind.Object, null, null);
            if (function != null && value instanceof Ast.ConditionalExpr choice) {
                // The interpreter looks for a tail call in each branch.
                return new ScalarNodes.If(semantics,
                        new ScalarNodes.Expr[] {expression(choice.condition())},
                        new ScalarNodes.Stmt[] {returning(choice.whenTrue())},
                        returning(choice.whenFalse()));
            }
            // A tail call replaces its caller's frame, so only the callee's
            // declared type is applied to the value.
            boolean tail = value instanceof Ast.CallExpr;
            boolean empty = value == null && function != null && function.returnType().name().equals("void");
            return new ScalarNodes.Return(returnSlot, value == null ? null : expression(value),
                    semantics, tail || empty ? null : function);
        }

        private ScalarNodes.Expr expression(Ast.Expr expression) {
            switch (expression) {
                case Ast.LiteralExpr literal -> {
                    Object value = literal.value();
                    if (!isScalar(value)) throw Declined.INSTANCE;
                    return new ScalarNodes.Literal(value);
                }
                case Ast.NameExpr name -> {
                    return ScalarNodesFactory.ReadLocalNodeGen.create(resolve(name.name(), false).slot());
                }
                case Ast.AssignExpr assignment -> {
                    if (!(assignment.target() instanceof Ast.NameExpr target)) throw Declined.INSTANCE;
                    ScalarNodes.Expr value = expression(assignment.value());
                    return ScalarNodesFactory.WriteLocalNodeGen.create(resolve(target.name(), true).slot(), value);
                }
                case Ast.ConditionalExpr choice -> {
                    return new ScalarNodes.Conditional(semantics, expression(choice.condition()),
                            expression(choice.whenTrue()), expression(choice.whenFalse()));
                }
                case Ast.UnaryExpr unary when dev.oreslang.types.IntegerWidths.resultType(unary.operator()) != null -> {
                    return ScalarNodesFactory.UnaryNodeGen.create(
                            semantics, unary.operator(), expression(unary.operand()));
                }
                case Ast.UnaryExpr unary -> {
                    return switch (unary.operator()) {
                        case "-", "!", "~", "+" -> ScalarNodesFactory.UnaryNodeGen.create(
                                semantics, unary.operator(), expression(unary.operand()));
                        default -> throw Declined.INSTANCE;
                    };
                }
                case Ast.BinaryExpr binary -> { return binary(binary); }
                case Ast.CallExpr call -> { return call(call); }
                default -> throw Declined.INSTANCE;
            }
        }

        private ScalarNodes.Expr binary(Ast.BinaryExpr binary) {
            String operator = binary.operator();
            return switch (operator) {
                case "&&", "||" -> new ScalarNodes.Logical(semantics, operator.equals("&&"),
                        expression(binary.left()), expression(binary.right()));
                case "<", "<=", ">", ">=", "eq", "==", "neq", "!=" -> ScalarNodesFactory.CompareNodeGen.create(
                        semantics, operator, expression(binary.left()), expression(binary.right()));
                case "+", "-", "*", "/", "%", "&", "|", "^^", "<<<", ">>>", "ashr" ->
                        ScalarNodesFactory.ArithmeticNodeGen.create(semantics, operator, checkedArithmetic,
                                expression(binary.left()), expression(binary.right()));
                default -> throw Declined.INSTANCE;
            };
        }

        private ScalarNodes.Expr call(Ast.CallExpr call) {
            if (call.callee() instanceof Ast.MemberExpr && !isLocal("Integer")
                    && call.origin() == Ast.CallOrigin.DIRECT && !call.typeArgumentsPresent()
                    && call.arguments().size() == 2) {
                String operation = names.integerOperation(function, call);
                if (operation == null) throw Declined.INSTANCE;
                callDepth = Math.max(callDepth, 1);
                return ScalarNodesFactory.ArithmeticNodeGen.create(semantics, operation, checkedArithmetic,
                        expression(call.arguments().get(0)), expression(call.arguments().get(1)));
            }
            if (!(call.callee() instanceof Ast.NameExpr callee) || isLocal(callee.name())
                    || call.origin() != Ast.CallOrigin.DIRECT || call.typeArgumentsPresent()) {
                throw Declined.INSTANCE;
            }
            Ast.FunctionDecl target = function == null
                    ? names.loopCall(call) : names.nestedCall(function, call);
            if (target == null) throw Declined.INSTANCE;
            Function callable = function(target);
            callDepth = Math.max(callDepth, callable.callDepth() + 1);
            ScalarNodes.Expr[] arguments = new ScalarNodes.Expr[call.arguments().size()];
            for (int i = 0; i < arguments.length; i++) arguments[i] = expression(call.arguments().get(i));
            return new ScalarNodes.Call(callable.target(), arguments);
        }
    }

    /** Immutable values a loop may take from, and give back to, its environment. */
    static boolean isScalar(Object value) {
        return value instanceof Long || value instanceof Double
                || value instanceof Boolean || value instanceof String;
    }
}
