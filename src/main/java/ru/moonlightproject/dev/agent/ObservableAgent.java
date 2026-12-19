package ru.moonlightproject.dev.agent;

import java.lang.instrument.Instrumentation;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.jar.JarFile;

public final class ObservableAgent {
    private static volatile boolean ready;

    private static JarFile bootstrap;

    private ObservableAgent() {}

    public static synchronized void agentmain(String ignored, Instrumentation instrumentation) throws Exception {
        if (ready) return;
        if (!instrumentation.isRetransformClassesSupported()) {
            throw new IllegalStateException("The JVM cannot retransform loaded classes");
        }
        if (bootstrap == null) {
            var path = Files.createTempFile("observable-bootstrap-", ".jar");
            path.toFile().deleteOnExit();
            try (var source = Objects.requireNonNull(ObservableAgent.class.getResourceAsStream("/observable-bootstrap.jar"))) {
                Files.copy(source, path, StandardCopyOption.REPLACE_EXISTING);
            }
            bootstrap = new JarFile(path.toFile());
            instrumentation.appendToBootstrapClassLoaderSearch(bootstrap);
        }
        TickTransformer transformer = new TickTransformer();
        instrumentation.addTransformer(transformer, true);
        try {
            for (Class<?> type : instrumentation.getAllLoadedClasses()) {
                if (TickTransformer.targets(type.getName().replace('.', '/')) && instrumentation.isModifiableClass(type)) {
                    instrumentation.retransformClasses(type);
                }
            }
            if (!transformer.hasEntityHook()) {
                throw new IllegalStateException("No compatible Minecraft server entity tick was found");
            }
            TickHooks.markReady();
            ready = true;
        } catch (Exception | LinkageError failure) {
            instrumentation.removeTransformer(transformer);
            throw failure;
        }
    }

    public static boolean isReady() {
        return ready;
    }
}
