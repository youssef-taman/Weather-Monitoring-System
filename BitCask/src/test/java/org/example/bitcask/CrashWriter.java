package org.example.bitcask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

final class CrashWriter {

    private CrashWriter() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            System.err.println("usage: CrashWriter <directory> <mode> <maxSegmentBytes> <syncOnPut> <puts>");
            Runtime.getRuntime().halt(2);
        }
        Path directory = Path.of(args[0]);
        String mode = args[1];
        long maxSegmentBytes = Long.parseLong(args[2]);
        boolean syncOnPut = Boolean.parseBoolean(args[3]);
        int puts = Integer.parseInt(args[4]);
        try {
            BitCask store = BitCask.open(directory, new BitCaskOptions(
                    false, syncOnPut, maxSegmentBytes, Duration.ZERO, 0.5));
            for (int i = 0; i < puts; i++) {
                store.put("key-" + i, "value-" + i);
            }
            switch (mode) {
                case "halt-after-puts" -> {
                }
                case "sync-then-halt" -> store.sync();
                case "close-then-halt" -> store.close();
                default -> {
                    System.err.println("unknown mode: " + mode);
                    Runtime.getRuntime().halt(2);
                }
            }
            Runtime.getRuntime().halt(0);
        } catch (Throwable failure) {
            failure.printStackTrace();
            Runtime.getRuntime().halt(1);
        }
    }

    static void run(Path directory, String mode, long maxSegmentBytes, boolean syncOnPut, int puts)
            throws IOException, InterruptedException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classPath = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));
        ProcessBuilder builder = new ProcessBuilder(
                java, "-cp", classPath, CrashWriter.class.getName(),
                directory.toString(), mode, Long.toString(maxSegmentBytes),
                Boolean.toString(syncOnPut), Integer.toString(puts));
        builder.redirectErrorStream(true);
        Process process = builder.start();
        boolean finished = process.waitFor(30, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            fail("crash writer timed out");
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), output);
    }
}
