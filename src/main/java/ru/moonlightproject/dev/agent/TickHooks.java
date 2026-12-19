package ru.moonlightproject.dev.agent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.AtomicReference;

public final class TickHooks {
    private static final System.Logger LOGGER = System.getLogger(TickHooks.class.getName());
    private static final MethodType START = MethodType.methodType(Object.class, String.class, Object.class, Object.class, Object.class);
    private static final MethodType END = MethodType.methodType(void.class, Object.class, long.class);
    private static final AtomicReference<Listener> ACTIVE = new AtomicReference<>();

    private record Listener(MethodHandle start, MethodHandle end) {}
    private record Sample(Listener listener, Object context, long nanos) {}

    private static volatile boolean ready;

    private TickHooks() {}

    public static void markReady() {
        ready = true;
    }

    public static Runnable register(MethodHandle start, MethodHandle end) {
        if (!ready) throw new IllegalStateException("The Observable Agent is not ready");
        if (!start.type().equals(START) || !end.type().equals(END)) {
            throw new IllegalArgumentException("Invalid Observable Agent callback signature");
        }
        Listener listener = new Listener(start, end);
        if (!ACTIVE.compareAndSet(null, listener)) throw new IllegalStateException("An agent profile is already active");
        return () -> ACTIVE.compareAndSet(listener, null);
    }

    public static Object begin(String kind, Object level, Object target, Object position) {
        Listener listener = ACTIVE.get();
        if (listener == null) return null;
        try {
            Object context = listener.start.invokeExact(kind, level, target, position);
            return context == null ? null : new Sample(listener, context, System.nanoTime());
        } catch (Throwable failure) {
            fail(listener, failure);
            return null;
        }
    }

    public static void end(Object token) {
        if (!(token instanceof Sample sample) || ACTIVE.get() != sample.listener) return;
        long elapsed = System.nanoTime() - sample.nanos;
        try {
            sample.listener.end.invokeExact(sample.context, elapsed);
        } catch (Throwable failure) {
            fail(sample.listener, failure);
        }
    }

    private static void fail(Listener listener, Throwable failure) {
        if (failure instanceof Error fatal && !(fatal instanceof LinkageError)) throw fatal;
        if (ACTIVE.compareAndSet(listener, null)) {
            LOGGER.log(System.Logger.Level.WARNING, "Disabled a failing Observable callback", failure);
        }
    }
}
