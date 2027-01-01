package dev.oreslang.runtime;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Runs a directly compiled program with ordinary actors. It has no parser, syntax tree or interpreter. */
public final class CompiledActorGuest {
    @FunctionalInterface
    public interface Installer {
        ActorRuntime.ActorCodeExecutor install(SharedCodeImageStore store, CompiledActorGuest host);
    }
    @FunctionalInterface
    public interface Main { CompiledFrame start(CompiledActorGuest host) throws Exception; }

    public record ActorDescriptor(String name, ActorRuntime.ActorKind kind, Installer installer) {
        public ActorDescriptor {
            Objects.requireNonNull(name);
            Objects.requireNonNull(kind);
            Objects.requireNonNull(installer);
        }
    }

    private record Registration(ActorRuntime.ActorKind kind, ActorRuntime.ActorCodeExecutor code) { }

    /** A {@code panic!} of the program: no {@code try} catches it. */
    private static final class Panic extends RuntimeException implements UntrappableTaskFailure {
        private Panic(String message) { super(message, null, true, false); }
    }

    private final ActorRuntime runtime;
    private final OresTimers timers;
    private final PrintStream stdout, stderr;
    private final Map<String, Registration> actors = new LinkedHashMap<>();
    private volatile boolean actorEnded, programEnded;

    private CompiledActorGuest(ActorRuntime runtime, OresTimers timers, SharedCodeImageStore images,
                               List<ActorDescriptor> descriptors, PrintStream stdout, PrintStream stderr) {
        this.runtime = runtime;
        this.timers = timers;
        this.stdout = stdout;
        this.stderr = stderr;
        for (ActorDescriptor descriptor : descriptors) {
            var code = Objects.requireNonNull(descriptor.installer().install(images, this));
            if (!code.codeImage().compiled()) throw new IllegalArgumentException("a compiled program needs compiled actors");
            if (actors.putIfAbsent(descriptor.name(), new Registration(descriptor.kind(), code)) != null)
                throw new IllegalArgumentException("two actors with the name " + descriptor.name());
        }
    }

    public static int run(String[] arguments, List<ActorDescriptor> actors, Main main) throws Exception {
        return run(arguments, actors, main, utf8(FileDescriptor.out), utf8(FileDescriptor.err));
    }

    private static PrintStream utf8(FileDescriptor descriptor) {
        return new PrintStream(new FileOutputStream(descriptor), false, StandardCharsets.UTF_8);
    }

    static int run(String[] arguments, List<ActorDescriptor> descriptors, Main main,
                   PrintStream stdout, PrintStream stderr) throws Exception {
        if (arguments.length != 0) throw new IllegalArgumentException("unknown option " + arguments[0]);
        // Printing and starting its own actors is all that such a program can do.
        IsolatePolicy policy = new IsolatePolicy(
                Set.of(IsolatePolicy.Capability.STDOUT, IsolatePolicy.Capability.ACTOR_SPAWN,
                        IsolatePolicy.Capability.SHARED_MEMORY),
                512L * 1024 * 1024, 8192, Duration.ofMinutes(10), false);
        try (SharedCodeImageStore images = new SharedCodeImageStore(); OresVM vm = OresVM.create(Runnable::run);
             OresTimers timers = new OresTimers(vm.nioReadiness())) {
            ActorRuntime runtime = vm.createActorRuntime(policy, ActorRuntime.DispatcherConfig.defaults(),
                    ActorRuntime.TurnExecutor.direct());
            CompiledActorGuest host = new CompiledActorGuest(runtime, timers, images, descriptors, stdout, stderr);
            long status;
            try {
                Object result = vm.rootScheduler().start(new CompiledFrame.Driver(runtime, main.start(host))).get();
                status = result == null ? 0 : (long) result;
            } catch (java.util.concurrent.ExecutionException failure) {
                host.programEnded = true;
                stderr.println("main failed: " + text(OresFuture.unwrap(failure)));
                return 1;
            }
            // Messages that were sent before main returned are still handled.
            runtime.drainLinkedExit();
            host.programEnded = true;
            if (stdout.checkError()) return 1;
            // As in native programs: an actor that could not be restarted makes the program fail.
            return host.actorEnded && status == 0 ? 2 : Math.toIntExact(status);
        } finally {
            stdout.flush();
            stderr.flush();
        }
    }

    public ActorRuntime.ActorRef<Object> spawn(String name, Object... arguments) {
        Registration actor = actors.get(name);
        if (actor == null) throw new IllegalArgumentException("unknown compiled actor " + name);
        return runtime.spawnProgramActor(actor.kind(), actor.code(), name, List.of(arguments), Map.of());
    }

    /** Runs a receive that can wait. Until it ends, a serial actor takes no other message. */
    public void receive(CompiledFrame receive) {
        var result = runtime.startActorReceiveTask(new CompiledFrame.Driver(runtime, receive));
        runtime.ownCurrentActorFuture(result);
        runtime.suspendCurrentUserMailboxUntil(result);
    }

    public OresScheduler.Step<Object> sleep(long millis) {
        if (millis < 0 || millis > 86_400_000L) throw new IllegalArgumentException("sleep milliseconds must be 0..86400000");
        return OresScheduler.sleepNanos(timers, TimeUnit.MILLISECONDS.toNanos(millis));
    }

    /** {@code stop! actor}: it handles what it has received, and then ends. */
    public void stop(ActorRuntime.ActorRef<Object> actor) { runtime.gracefulStop(actor); }

    /** One whole line, in the order of the calls. A reader that is slow slows its writers down. */
    public void println(String text) {
        synchronized (stdout) {
            stdout.print(text + "\n");
            stdout.flush();
        }
    }

    public void reportFailure(String actor, Throwable failure, boolean restarts) {
        // The end of the program stops what still waits; that is no failure of an actor.
        if (programEnded) return;
        if (!restarts) actorEnded = true;
        synchronized (stderr) {
            stderr.print("actor " + actor + (restarts ? " restarted" : " ended") + " after a failure: " + text(failure) + "\n");
            stderr.flush();
        }
    }

    private static String text(Throwable failure) {
        return failure instanceof GuestOrdinaryThrow guest ? guest.error().message() : failure.getMessage();
    }

    /** {@code throw!} */
    public static RuntimeException thrown(GuestErrorValue error) { return GuestOrdinaryThrow.sourceRethrow(error); }
    /** {@code panic!} */
    public static RuntimeException panic(GuestErrorValue error) { return new Panic(error.message()); }
    /** Makes a statement of an expression without a result. */
    public static void done(Object nothing) { }
}
