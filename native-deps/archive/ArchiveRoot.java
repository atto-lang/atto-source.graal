package atto.archive;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Interpreter entry for a trusted, immutable checker result. Each execution
 * owns its worker, payload, handles and scalar slots. No guest native access. */
public final class ArchiveRoot extends RootNode {
    @Children private final Step[] steps;
    private final boolean prepare;
    private final int result;

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException("E_NATIVE_SESSION");
    }

    private ArchiveRoot(String plan) {
        super(null);
        require(plan.length() >= 6 && plan.length() <= 195 && plan.length() % 3 == 0);
        steps = new Step[plan.length() / 3 - 1];
        boolean live = false, needsPrepare = false;
        int selected = -1;
        // Validate the complete plan, including all references, before starting a worker.
        for (int i = 0; i <= steps.length; ++i) {
            int offset = 3 * i;
            char op = plan.charAt(offset);
            int a = plan.charAt(offset + 1) - '0', b = plan.charAt(offset + 2) - '0';
            require(a >= 0 && a <= 9 && b >= 0 && b <= 9);
            int ref = a * 10 + b;
            require((op == 'r') == (i == steps.length));
            switch (op) {
                case 'a' -> require(ref == 0);
                case 'p' -> { require(ref == 0 && !live); live = needsPrepare = true; }
                case 'c' -> { require(ref == 0 && live); live = false; }
                case 's', 'v', 'r' -> {
                    require(ref < i && "asv".indexOf(steps[ref].op) >= 0);
                    if (op == 's') require(live);
                    if (op == 'r') selected = ref;
                }
                default -> throw new IllegalArgumentException("E_NATIVE_PLAN");
            }
            if (op != 'r') steps[i] = new Step(op, ref);
        }
        result = selected;
        prepare = needsPrepare;
    }

    private static final class Step extends Node {
        private final char op;
        private final int ref;
        Step(char op, int ref) { this.op = op; this.ref = ref; }

        long execute(Session s, long[] values) throws IOException {
            return switch (op) {
                case 'p' -> {
                    long next = s.call(5, 0);
                    require(next > s.lastGeneration);
                    s.generation = s.lastGeneration = next;
                    yield 0;
                }
                case 'c' -> { s.release(); yield 0; }
                case 'a' -> {
                    long row = s.call(2, 0);
                    require(row > 0);
                    yield row;
                }
                case 'v', 's' -> {
                    long size = s.call(op == 's' ? 6 : 3, values[ref]);
                    require(size == s.payload.length);
                    yield size;
                }
                default -> throw new IllegalStateException();
            };
        }
    }

    @Override public Object execute(VirtualFrame frame) {
        var s = (Session)frame.getArguments()[0];
        var values = new long[steps.length];
        try {
            if (prepare) require((s.call(8, 0) & 1) == 1);
            require(s.call(1, 0) == 1);
            try {
                for (int i = 0; i < steps.length; i++) values[i] = steps[i].execute(s, values);
            } finally {
                // Recoverable call failures keep framing. A lost reply poisons it.
                try {
                    if (s.aligned && s.generation != 0) s.release();
                } finally {
                    if (s.aligned) require(s.call(4, 0) == 1);
                }
            }
            return values[result];
        } catch (IOException e) {
            throw new IllegalStateException("E_NATIVE_SESSION_IO", e);
        }
    }

    private static final class Session {
        final InputStream reply;
        final OutputStream request;
        final byte[] payload;
        long generation, lastGeneration;
        boolean aligned = true;

        Session(Process worker, byte[] data) {
            reply = worker.getInputStream();
            request = worker.getOutputStream();
            payload = data;
        }

        void release() throws IOException {
            require(generation > 0);
            try { require(call(7, 0) == 1); }
            finally { generation = 0; } // A failed close is never replayed.
        }

        @TruffleBoundary
        long call(int op, long row) throws IOException {
            require(aligned);
            aligned = false;
            boolean bytes = op == 2 || op == 3 || op == 6;
            var header = ByteBuffer.allocate(21).order(ByteOrder.LITTLE_ENDIAN);
            header.position(4);
            header.put((byte)op);
            if (op == 6 || op == 7) header.putLong(generation);
            if (op == 3 || op == 6) header.putLong(row);
            header.putInt(0, header.position() - 4 + (bytes ? payload.length : 0));
            request.write(header.array(), 0, header.position());
            if (bytes) request.write(payload);
            request.flush();
            var line = new StringBuilder();
            for (;;) {
                int c = reply.read();
                if (c == '\n') break;
                require(c >= 32 && c < 127 && line.length() < 21);
                line.append((char)c);
            }
            require(reply.available() == 0);
            if (line.toString().equals("6 0")) {
                aligned = true;
                throw new IOException("E_NATIVE_CALL");
            }
            require(line.toString().matches("0 (0|[1-9][0-9]{0,18})"));
            long value = Long.parseLong(line.substring(2));
            aligned = true;
            return value;
        }
    }

    private static <T> T bounded(long deadline, Callable<T> work) throws Exception {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) throw new TimeoutException();
        var task = new FutureTask<>(work);
        Thread.ofPlatform().daemon().start(task);
        return task.get(remaining, TimeUnit.NANOSECONDS);
    }

    // Trusted host arguments: checked digest, plan, then the nine archive grant fields.
    public static void main(String[] a) throws Exception {
        require(a.length == 11 && a[0].matches("[a-f0-9]{64}") && a[2].equals("regular")
            && a[3].equals("archive_store") && a[4].equals("session_blocking") && a[5].equals(a[0]));
        for (int i = 6; i <= 9; ++i) require(Path.of(a[i]).isAbsolute());
        require(a[10].matches("0|[1-9][0-9]{0,6}"));
        int length = Integer.parseInt(a[10]);
        require(length <= 1048576);
        var target = new ArchiveRoot(a[1]).getCallTarget();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        byte[] data = bounded(deadline, () -> System.in.readNBytes(length + 1));
        require(data.length == length);
        var process = new ProcessBuilder(a[6],a[7],"--profile","regular","--allow-native",
            a[3],a[5],"--host",a[8],a[9],"serve-bytes",a[4]);
        process.environment().clear();
        process.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process worker = process.start();
        long answer;
        try {
            answer = bounded(deadline, () -> {
                var s = new Session(worker, data);
                long value = (long)target.call(s);
                s.request.close();
                require(s.reply.read() == -1 && worker.waitFor() == 0);
                return value;
            });
        } finally {
            if (worker.isAlive()) {
                worker.destroyForcibly();
                boolean interrupted = false;
                while (worker.isAlive()) {
                    try { worker.waitFor(); }
                    catch (InterruptedException e) { interrupted = true; }
                }
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        System.err.println("archive-session-v1 runtime=" + Truffle.getRuntime().getName()
            + " target=" + target.getClass().getName());
        System.out.println(answer);
        if (System.out.checkError()) throw new IOException("E_NATIVE_OUTPUT");
    }
}
