package io.pickoff.app.runtime.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

record AppJarRun(int exitCode, String log) {
    static AppJarRun run(Path jar, Path directory, Map<String, String> environment, String mode, String... options)
            throws IOException, InterruptedException {
        var arguments = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", jar.toAbsolutePath().toString(), mode));
        arguments.addAll(List.of(options));
        Path logFile = Files.createTempFile(directory, mode + "-", ".log");
        var command = new ProcessBuilder(arguments).directory(directory.toFile())
                .redirectErrorStream(true).redirectOutput(logFile.toFile());
        command.environment().clear();
        command.environment().putAll(environment);
        Process process = command.start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), () -> mode + " 실행 시간 초과: " + logFile);
            return new AppJarRun(process.exitValue(), Files.readString(logFile));
        } finally {
            process.destroyForcibly();
        }
    }

    void succeeds() {
        assertEquals(0, exitCode, log);
    }

    void failsWith(String message) {
        assertNotEquals(0, exitCode, log);
        assertTrue(log.contains(message), log);
    }
}
