package ru.moonlightproject.dev.agent;

import com.sun.tools.attach.VirtualMachine;
import java.nio.file.Path;

public final class Attach {
    private Attach() {}

    public static void main(String[] args) throws Exception {
        long parent = ProcessHandle.current().parent().orElseThrow().pid();
        if (args.length != 2 || !Long.toString(parent).equals(args[0])) {
            throw new IllegalArgumentException("Expected the parent JVM PID and the Observable Agent path");
        }
        VirtualMachine vm = VirtualMachine.attach(args[0]);
        try {
            vm.loadAgent(Path.of(args[1]).toAbsolutePath().toString());
        } finally {
            vm.detach();
        }
    }
}
