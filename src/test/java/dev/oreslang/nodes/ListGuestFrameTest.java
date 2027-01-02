package dev.oreslang.nodes;

import dev.oreslang.parser.ListPlan;
import dev.oreslang.parser.ListPlan.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Test-only traversal of the frame operations, independent of Truffle dispatch. */
public final class ListGuestFrameTest {
    private static void run(List<Op> steps, ListGuestFrame frame) {
        for (Op op : steps) {
            if (op instanceof Loop loop) {
                frame.begin(loop.binder().id());
                while (frame.advance(loop.source().id(), loop.binder().id()))
                    run(loop.body(), frame);
            } else if (op instanceof Guard guard) {
                if (frame.keep(guard.predicate().id())) run(guard.body(), frame);
            } else frame.execute(op);
        }
    }

    public static void main(String[] args) throws Exception {
        for (String file : args) {
            var plan = ListPlan.check(Files.readString(Path.of(file)));
            var frame = new ListGuestFrame(plan.slots());
            run(plan.steps(), frame);
            int expected = file.endsWith("/reversed.atto") ? 1 : 42;
            if (frame.status != expected) throw new AssertionError(file + " returned " + frame.status);
            System.out.println(file + " frame result " + frame.status);
        }
    }
}
