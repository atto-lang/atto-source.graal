package dev.oreslang.nodes;

import dev.oreslang.parser.ListPlan.*;
import java.util.Arrays;

/** Per-invocation scalar slots, list storage, initialized lengths and loop cursors. */
final class ListGuestFrame {
    private final long[] scalar;
    private final long[][] lists;
    private final int[] length;
    private final int[] cursor;
    int status = -1;

    ListGuestFrame(int slots) {
        scalar = new long[slots];
        lists = new long[slots][];
        length = new int[slots];
        cursor = new int[slots];
    }

    void begin(int binder) { cursor[binder] = 0; }

    boolean advance(int source, int binder) {
        int index = cursor[binder];
        if (index >= length[source]) return false;
        scalar[binder] = lists[source][index];
        cursor[binder] = index + 1;
        return true;
    }

    boolean keep(int predicate) { return scalar[predicate] != 0; }

    void execute(Op op) {
        switch (op) {
            case Constant c -> scalar[c.target().id()] = c.value();
            case Reserve r -> {
                int dest = r.list().id();
                // Slots cannot escape the checked plan or alias another list.
                if (lists[dest] == null) lists[dest] = new long[r.list().capacity()];
                length[dest] = 0;
            }
            case Append a -> {
                int dest = a.list().id();
                lists[dest][length[dest]] = scalar[a.item().id()];
                length[dest]++;
            }
            case Binary b -> {
                int left = b.left().id(), right = b.right().id();
                long x = scalar[left], y = scalar[right];
                long result;
                if (b.left().kind() == Kind.LIST || b.left().kind() == Kind.BOOL_LIST) {
                    result = Arrays.equals(lists[left], 0, length[left],
                            lists[right], 0, length[right]) ? 1 : 0;
                } else {
                    result = switch (b.operator()) {
                        case "+" -> x + y;
                        case "-" -> x - y;
                        case "*" -> x * y;
                        case "eq" -> x == y ? 1 : 0;
                        case "neq" -> x != y ? 1 : 0;
                        case "<" -> x < y ? 1 : 0;
                        case "<=" -> x <= y ? 1 : 0;
                        case ">" -> x > y ? 1 : 0;
                        case ">=" -> x >= y ? 1 : 0;
                        default -> throw new IllegalStateException("unknown checked binary operation");
                    };
                }
                scalar[b.target().id()] = result;
            }
            case Finish f -> status = f.condition() == null || keep(f.condition().id()) ? f.yes() : f.no();
            case Loop ignored -> throw new IllegalStateException("loop requires its own node");
            case Guard ignored -> throw new IllegalStateException("guard requires its own node");
        }
    }
}
