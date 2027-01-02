package atto.buffer;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;
import java.util.Arrays;

/** The checked native operation is a guest root. Its call target never
 * captures executable paths, input bytes or a previous invocation's grant. */
public final class TruffleBuffer extends RootNode {
    private final BufferPlan plan;

    private TruffleBuffer(BufferPlan plan) {
        super(null);
        this.plan = plan;
    }

    @Override public String getName() { return "native-buffer-v1"; }

    @Override public Object execute(VirtualFrame frame) {
        return invoke(plan, (String[])frame.getArguments()[0]);
    }

    @TruffleBoundary
    private static byte[] invoke(BufferPlan plan, String[] grant) {
        try {
            return BufferHost.invoke(plan.module(), plan.symbol(), plan.digest(), grant);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("E_NATIVE_CANCELLED", e);
        } catch (Exception e) {
            throw new IllegalStateException("E_NATIVE_CALL", e);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 15) throw new IllegalArgumentException("E_NATIVE_DENIED");
        var plan = BufferPlan.lower(Arrays.copyOf(args, 5));
        var target = new TruffleBuffer(plan).getCallTarget();
        var result = (byte[])target.call((Object)Arrays.copyOfRange(args, 5, args.length));
        System.err.println("native-buffer-v1 runtime=" + Truffle.getRuntime().getName()
            + " target=" + target.getClass().getName());
        BufferHost.publish(result);
    }
}
