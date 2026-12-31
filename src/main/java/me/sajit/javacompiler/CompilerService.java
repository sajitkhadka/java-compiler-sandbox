package me.sajit.javacompiler;

import jakarta.annotation.PreDestroy;
import me.sajit.javacompiler.worker.CompileWorker;
import me.sajit.javacompiler.worker.DebugRecorder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * Compiles and runs code on this machine. With {@code sandbox.isolated} (the runner pod) every program gets a Linux user
 * and a work directory of its own; without it (local development) programs run as the server's user, so never expose that.
 */
@Service
@Profile("!web")
public class CompilerService implements CodeRunner {
    static final int MAX_CODE_CHARS = 64 * 1024;
    static final int MAX_OUTPUT_CHARS = 64 * 1024;
    static final int MAX_STDIN_CHARS = 64 * 1024;
    private static final int MAX_TRACE_CHARS = 3 << 20; // A little over where the recorder stops by itself.
    private static final int MAX_INPUT_COUNT = 100;
    private static final int MAX_CONCURRENT_RUNS = 4;
    private static final int MAX_CONCURRENT_DEBUGS = 2; // They need more memory.
    private static final int COMPILE_WORKERS = 2;
    private static final int MAX_CONCURRENT_CHECKS = COMPILE_WORKERS - 1; // Typing never takes the last compiler.
    private static final int CHECK_WAIT = 1; //sec
    private static final int FIRST_RUN_UID = 20001;
    private static final int FIRST_WORKER_UID = 20101;
    private static final long MAX_RUN_MEMORY = 320L << 20; // All processes of one run together.
    private static final long MAX_DEBUG_MEMORY = 448L << 20; // The recorder is a second JVM.
    private static final int MEMORY_POLL_MILLIS = 100;
    private static final int TIMEOUT = 5; //sec
    private static final int DEBUG_TIMEOUT = 12; //sec, of which the recorder records 6
    private static final int READER_JOIN_TIMEOUT = 2; //sec
    private static final int KILLED_READER_JOIN_MILLIS = 500;
    // Only what the JVM needs to start; everything else in the server's environment is withheld from user code.
    private static final Set<String> SAFE_ENV = Set.of("PATH", "SYSTEMROOT", "TEMP", "TMP", "TMPDIR");

    // One cheap virtual thread per stdin writer / output reader; the semaphore bounds how many exist.
    private static final ExecutorService EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private final BlockingQueue<Slot> slots = new LinkedBlockingQueue<>();
    // Separate from the run slots, so people typing never keep others from running.
    private final Semaphore checkSlots = new Semaphore(MAX_CONCURRENT_CHECKS);
    private final Semaphore debugSlots = new Semaphore(MAX_CONCURRENT_DEBUGS);
    private final CompilePool compilers;

    /** Where one program at a time runs. {@code user} and {@code workDir} are null when not isolated. */
    private record Slot(SandboxUser user, Path workDir) {}

    public CompilerService(@Value("${sandbox.isolated:false}") boolean isolated,
                           @Value("${sandbox.work-root:/work}") Path workRoot) throws IOException {
        if (isolated) {
            // Programs may pass through the temp directory to their own classes, but not list it.
            Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rwx--x--x"));
            // The volume outlives the container; without this, crashes would fill it up.
            try (DirectoryStream<Path> old = Files.newDirectoryStream(tmp, "{java-compiler-request-,compile-worker-}*")) {
                old.forEach(CompilerService::deleteDirectory);
            }
            // Kubernetes makes this one writable for everybody.
            Path terminationLog = Path.of("/dev/termination-log");
            if (Files.exists(terminationLog)) {
                Files.setPosixFilePermissions(terminationLog, PosixFilePermissions.fromString("rw-------"));
            }
        }
        for (int i = 0; i < MAX_CONCURRENT_RUNS; i++) {
            Slot slot = new Slot(null, null);
            if (isolated) {
                slot = new Slot(new SandboxUser(FIRST_RUN_UID + i), workRoot.resolve(String.valueOf(i + 1)));
                slot.user.claim(slot.workDir);
            }
            release(slot);
        }
        compilers = new CompilePool(EXECUTOR, IntStream.range(0, COMPILE_WORKERS)
                .mapToObj(i -> isolated ? new SandboxUser(FIRST_WORKER_UID + i) : null).toList());
    }

    /** Cleans the slot in the background and only then offers it to the next program. */
    private void release(Slot slot) {
        if (slot.user == null) {
            slots.add(slot);
            return;
        }
        EXECUTOR.execute(() -> {
            try {
                slot.user.reset(slot.workDir);
                slots.add(slot);
            } catch (Throwable e) {
                SandboxUser.stopServer("could not clean " + slot.workDir + ": " + e);
            }
        });
    }

    @PreDestroy
    void close() {
        compilers.close();
    }

    static void keepSafeEnvironment(ProcessBuilder builder) {
        builder.environment().keySet().removeIf(name -> !SAFE_ENV.contains(name.toUpperCase(Locale.ROOT)));
    }

    private static final Pattern COMMENTS = Pattern.compile("//[^\\n]*|/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern PUBLIC_CLASS =
            Pattern.compile("\\bpublic\\s+(?:(?:final|abstract|strictfp)\\s+)*class\\s+([A-Za-z_$][A-Za-z0-9_$]*)");
    private static final Pattern ANY_CLASS = Pattern.compile("\\bclass\\s+([A-Za-z_$][A-Za-z0-9_$]*)");

    /** The public class if there is one (javac requires the file to carry its name), else the first class. */
    static String extractClassName(String sourceCode) {
        String code = COMMENTS.matcher(sourceCode).replaceAll(" ");
        Matcher matcher = PUBLIC_CLASS.matcher(code);
        if (matcher.find()) {
            return matcher.group(1);
        }
        matcher = ANY_CLASS.matcher(code);
        return matcher.find() ? matcher.group(1) : null;
    }

    private Map<String, Object> validateInputArguments(String javaCode, String inputStr) {
        Map<String, Object> result = new HashMap<>();
        result.put("isValid", true);
        int expectedInputCount = countExpectedInputs(javaCode);
        List<Map<String, Object>> errorDetails = new ArrayList<>();

        // If no inputs are expected, return valid
        if (expectedInputCount == 0) {
            return result;
        }

        // If input is empty and inputs are expected
        if (inputStr == null || inputStr.trim().isEmpty()) {
            result.put("isValid", false);
            Map<String, Object> errorInfo = new HashMap<>();
            errorInfo.put("message", "Input required: Expected " + expectedInputCount + " input argument(s).");
            errorInfo.put("line", findInputLineNumber(javaCode));
            errorDetails.add(errorInfo);
            result.put("errors", errorDetails);
            return result;
        }

        // Check input count
        String[] inputArgs = inputStr.trim().split("\\s+");

        if (inputArgs.length < expectedInputCount) {
            result.put("isValid", false);
            Map<String, Object> errorInfo = new HashMap<>();
            errorInfo.put("message", String.format(
                    "Input mismatch: Expected %d input argument(s), but got %d.",
                    expectedInputCount,
                    inputArgs.length));
            errorInfo.put("line", findInputLineNumber(javaCode));
            errorDetails.add(errorInfo);
            result.put("errors", errorDetails);
        }

        return result;
    }

    private int countExpectedInputs(String javaCode) {
        Pattern scannerPattern = Pattern.compile("new\\s+Scanner\\s*\\(\\s*System\\.in\\s*\\)");
        Pattern nextIntPattern = Pattern.compile("\\.nextInt\\(\\)");
        Pattern nextDoublePattern = Pattern.compile("\\.nextDouble\\(\\)");
        Pattern nextLinePattern = Pattern.compile("\\.nextLine\\(\\)");

        Matcher scannerMatcher = scannerPattern.matcher(javaCode);

        if (!scannerMatcher.find()) {
            return 0;
        }

        int inputCount = 0;
        Matcher nextIntMatcher = nextIntPattern.matcher(javaCode);
        Matcher nextDoubleMatcher = nextDoublePattern.matcher(javaCode);
        Matcher nextLineMatcher = nextLinePattern.matcher(javaCode);

        while (nextIntMatcher.find()) inputCount++;
        while (nextDoubleMatcher.find()) inputCount++;
        while (nextLineMatcher.find()) inputCount++;

        return inputCount;
    }

    private int findInputLineNumber(String javaCode) {
        String[] lines = javaCode.split("\n");
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].contains("new Scanner(System.in)") ||
                    lines[i].contains(".nextInt()") ||
                    lines[i].contains(".nextDouble()") ||
                    lines[i].contains(".nextLine()")) {
                return i + 1;
            }
        }
        return -1;
    }

    private static ResponseEntity<Map<String, Object>> formatMessage(HttpStatus httpStatus, String status, String message) {
        List<Map<String, Object>> errorDetails = new ArrayList<>();
        Map<String, Object> errorInfo = new HashMap<>();
        errorInfo.put("line", 0);
        errorInfo.put("message", message == null ? "Unexpected error" : message);
        errorDetails.add(errorInfo);
        return ResponseEntity.status(httpStatus).body(Map.of(
                "status", status,
                "errors", errorDetails
        ));
    }

    private static ResponseEntity<Map<String, Object>> formatMessage(String status, String message) {
        return formatMessage(HttpStatus.OK, status, message);
    }

    /**
     * Drains a stream completely but keeps only the first {@code max} chars, so a chatty program can neither
     * block on a full pipe nor exhaust our heap. What has arrived so far can be read even while the drain is stuck or failed.
     */
    private static final class CappedOutput {
        private final int max;
        private final StringBuilder sb = new StringBuilder();
        private boolean truncated;

        CappedOutput(int max) {
            this.max = max;
        }

        Void drain(InputStream stream) throws IOException {
            try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                char[] buf = new char[4096];
                int n;
                while ((n = reader.read(buf)) != -1) {
                    append(buf, n);
                }
            }
            return null;
        }

        private synchronized void append(char[] buf, int n) {
            int room = max - sb.length();
            if (room > 0) {
                sb.append(buf, 0, Math.min(n, room));
            }
            if (n > room) {
                truncated = true;
            }
        }

        /** Without a last line that was cut off. */
        synchronized String wholeLines() {
            return sb.substring(0, sb.lastIndexOf("\n") + 1);
        }

        synchronized String text() {
            return truncated ? sb + "\n... output truncated at " + max + " characters" : sb.toString();
        }
    }

    /** The legacy "input" field: whitespace-separated values, one per line. Returns null after filling {@code problem} if the count is wrong. */
    private String legacyInputToStdin(String javaCode, String input, StringBuilder problem) {
        int expectedInputCount = countExpectedInputs(javaCode);
        String[] inputs = input == null || input.isBlank() ? new String[0] : input.trim().split("\\s+");

        if (inputs.length < expectedInputCount) {
            problem.append(String.format(
                    "Insufficient input: Expected %d input argument(s), but got %d.",
                    expectedInputCount, inputs.length
            ));
            return null;
        } else if (inputs.length > MAX_INPUT_COUNT) {
            problem.append(String.format(
                    "Too many input: Expected less than %d input argument(s), but got %d.", MAX_INPUT_COUNT, inputs.length));
            return null;
        }
        return inputs.length == 0 ? "" : String.join("\n", inputs) + "\n";
    }

    /** The original response fields plus what a richer client needs to tell the two streams and the failure modes apart. */
    private static ResponseEntity<Map<String, Object>> runResult(ResponseEntity<Map<String, Object>> base, String stdout, String stderr,
                                                                 Integer exitCode, boolean timedOut, long durationMs) {
        Map<String, Object> body = new LinkedHashMap<>(base.getBody());
        body.put("phase", "run");
        body.put("stdout", stdout);
        body.put("stderr", stderr);
        body.put("exitCode", exitCode);
        body.put("timedOut", timedOut);
        body.put("durationMs", durationMs);
        return ResponseEntity.status(base.getStatusCode()).body(body);
    }

    /** Adds what only a recorded run has. */
    private static ResponseEntity<Map<String, Object>> withTrace(ResponseEntity<Map<String, Object>> result, String trace) {
        result.getBody().put("output", result.getBody().get("stdout"));
        // Text and not JSON: it comes from the program's own processes, so nothing on the way should have to read it.
        result.getBody().put("trace", trace);
        return result;
    }

    /** @param breakpoints null to just run the program, else it is recorded */
    private ResponseEntity<Map<String, Object>> execute(Slot slot, Path classDir, String className, String stdin, List<Integer> breakpoints) {
        boolean debug = breakpoints != null;
        Process process = null;
        try {
            Path workDir = slot.workDir != null ? slot.workDir : Files.createDirectory(classDir.resolve("work"));
            List<String> command = List.of("java", "-Xmx128m", "-Xss512k", "-XX:+UseSerialGC", "-XX:+ExitOnOutOfMemoryError", "-XX:-UsePerfData",
                    "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-Djava.io.tmpdir=" + workDir,
                    "-cp", classDir.toString(), className);
            if (debug) {
                List<String> recorder = new ArrayList<>(List.of("java", "-Xmx96m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData",
                        "-XX:+ExitOnOutOfMemoryError", "-cp", compilers.classDir().toString(), DebugRecorder.class.getName(),
                        breakpoints.stream().map(String::valueOf).collect(Collectors.joining(","))));
                recorder.addAll(command);
                command = recorder;
            }
            ProcessBuilder processBuilder = new ProcessBuilder(slot.user != null ? slot.user.wrap(workDir, command) : command);
            if (slot.user == null) {
                processBuilder.directory(workDir.toFile());
            }
            // The submitted program must not see the server's environment (tokens, credentials, config).
            keepSafeEnvironment(processBuilder);
            long startedAt = System.nanoTime();
            process = processBuilder.start();
            final Process proc = process;

            // Start the readers first: if they only start after the process exits, anything beyond the pipe buffer deadlocks it.
            // The recorder writes its trace to stdout, and all that the program prints to stderr.
            CappedOutput stdout = new CappedOutput(debug ? MAX_TRACE_CHARS : MAX_OUTPUT_CHARS);
            CappedOutput stderr = new CappedOutput(MAX_OUTPUT_CHARS);
            Future<Void> outputFuture = EXECUTOR.submit(() -> stdout.drain(proc.getInputStream()));
            Future<Void> errorFuture = EXECUTOR.submit(() -> stderr.drain(proc.getErrorStream()));
            EXECUTOR.submit(() -> {
                try (OutputStream processInput = proc.getOutputStream()) {
                    processInput.write(stdin.getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // The program exited without reading all of its input.
                }
            });

            long maxMemory = debug ? MAX_DEBUG_MEMORY : MAX_RUN_MEMORY;
            boolean outOfMemory = false;
            boolean ended;
            do {
                ended = process.waitFor(MEMORY_POLL_MILLIS, TimeUnit.MILLISECONDS);
                outOfMemory = !ended && slot.user != null && (slot.user.memoryBytes() > maxMemory || SandboxUser.containerNearlyFull());
            } while (!ended && !outOfMemory && System.nanoTime() - startedAt < TimeUnit.SECONDS.toNanos(debug ? DEBUG_TIMEOUT : TIMEOUT));
            boolean timedOut = !ended && !outOfMemory;
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            if (slot.user != null) {
                // Also after a normal exit: what the program left in the background must not hold its output open.
                slot.user.killAll();
            }
            if (!ended) {
                if (slot.user == null) {
                    // Kill through the handle: on Linux, Process.destroyForcibly() also closes our end of the pipes under the readers.
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.toHandle().destroyForcibly();
                }
                for (Future<Void> reader : List.of(outputFuture, errorFuture)) {
                    try {
                        reader.get(KILLED_READER_JOIN_MILLIS, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException | ExecutionException ignored) {
                        // An orphaned grandchild can hold the pipe open; report what has arrived so far.
                    }
                }
                String reason = timedOut ? "Execution timed out" : "Memory limit exceeded";
                if (debug) {
                    return withTrace(runResult(formatMessage("error", reason), stderr.text(), "", null, timedOut, durationMs), stdout.wholeLines());
                }
                return runResult(formatMessage("error", reason), stdout.text(), stderr.text(), null, timedOut, durationMs);
            }

            outputFuture.get(READER_JOIN_TIMEOUT, TimeUnit.SECONDS);
            errorFuture.get(READER_JOIN_TIMEOUT, TimeUnit.SECONDS);
            String output = debug ? stderr.text() : stdout.text();
            String error = debug ? "" : stderr.text();
            String combinedOutput = (output + error).trim();

            int exitCode = process.exitValue();
            ResponseEntity<Map<String, Object>> base = exitCode != 0
                    ? formatMessage("error", combinedOutput.isEmpty() ? "Execution failed" : combinedOutput)
                    : ResponseEntity.ok(Map.of(
                            "status", "success",
                            "message", combinedOutput.isEmpty() ? "No output" : combinedOutput));
            ResponseEntity<Map<String, Object>> result = runResult(base, output, error, exitCode, false, durationMs);
            return debug ? withTrace(result, stdout.wholeLines()) : result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return formatMessage("error", "Execution interrupted");
        } catch (Exception e) {
            return formatMessage("error", e.getMessage());
        } finally {
            if (process != null && slot.user == null) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    /** The answer to missing or oversized fields, or null. The web pod asks too, before it copies anything. */
    static ResponseEntity<Map<String, Object>> refuse(String javaCode, String stdin) {
        if (javaCode == null || javaCode.isBlank()) {
            return formatMessage(HttpStatus.BAD_REQUEST, "error", "The 'code' field is required.");
        }
        if (javaCode.length() > MAX_CODE_CHARS) {
            return formatMessage(HttpStatus.PAYLOAD_TOO_LARGE, "error",
                    "Code is too large: the limit is " + MAX_CODE_CHARS + " characters.");
        }
        if (stdin != null && stdin.length() > MAX_STDIN_CHARS) {
            return formatMessage(HttpStatus.PAYLOAD_TOO_LARGE, "error",
                    "Stdin is too large: the limit is " + MAX_STDIN_CHARS + " characters.");
        }
        return null;
    }

    @Override
    public ResponseEntity<Map<String, Object>> compile(String javaCode, String inputStr, String stdin) {
        ResponseEntity<Map<String, Object>> refusal = refuse(javaCode, stdin);
        if (refusal != null) {
            return refusal;
        }
        if (stdin == null && extractClassName(javaCode) != null) {
            Map<String, Object> validationResult = validateInputArguments(javaCode, inputStr);
            if (!(boolean) validationResult.get("isValid")) {
                return ResponseEntity.ok(Map.of(
                        "status", "error",
                        "errors", validationResult.get("errors")
                ));
            }
        }

        return compileAndRun(javaCode, inputStr, stdin, null);
    }

    @Override
    public ResponseEntity<Map<String, Object>> debug(String javaCode, String stdin, List<Integer> breakpoints) {
        ResponseEntity<Map<String, Object>> refusal = refuse(javaCode, stdin);
        if (refusal != null) {
            return refusal;
        }
        if (!debugSlots.tryAcquire()) {
            return busy("The server is busy debugging other programs. Please retry in a few seconds.");
        }
        try {
            return compileAndRun(javaCode, null, stdin == null ? "" : stdin, breakpoints);
        } finally {
            debugSlots.release();
        }
    }

    private ResponseEntity<Map<String, Object>> compileAndRun(String javaCode, String inputStr, String stdin, List<Integer> breakpoints) {
        String className = extractClassName(javaCode);
        if (className == null) {
            return formatMessage(HttpStatus.BAD_REQUEST, "error", "No class declaration found in the code.");
        }
        Slot slot = slots.poll();
        if (slot == null) {
            return busy("The server is busy running other programs. Please retry in a few seconds.");
        }

        Path requestTempDir = null;
        try {
            CompileWorker.Result compiled = compilers.submit(
                    breakpoints == null ? CompileWorker.COMPILE : CompileWorker.COMPILE_FOR_DEBUG, className, javaCode);
            if (compiled.failed()) {
                return formatMessage("error", "The code could not be compiled: the compiler ran out of time or memory.");
            }
            if (!compiled.success()) {
                List<Map<String, Object>> errorDetails = new ArrayList<>();
                for (CompileWorker.Problem problem : compiled.problems()) {
                    Map<String, Object> errorInfo = new HashMap<>();
                    if (problem.line() > 0) {
                        errorInfo.put("line", problem.line());
                        errorInfo.put("column", problem.column());
                    }
                    errorInfo.put("message", problem.message());
                    errorDetails.add(errorInfo);
                }
                return ResponseEntity.ok(Map.of(
                        "status", "error",
                        "phase", "compile",
                        "errors", errorDetails
                ));
            }
            if (stdin == null) {
                StringBuilder problem = new StringBuilder();
                stdin = legacyInputToStdin(javaCode, inputStr, problem);
                if (stdin == null) {
                    return formatMessage("error", problem.toString());
                }
            }
            requestTempDir = Files.createTempDirectory("java-compiler-request-");
            writeClasses(requestTempDir, compiled.classes(), slot.user);
            return execute(slot, requestTempDir, compiled.mainClass(), stdin, breakpoints);
        } catch (TimeoutException e) {
            return busy("The server is busy compiling other programs. Please retry in a few seconds.");
        } catch (Exception e) {
            return formatMessage("error", e.getMessage());
        } finally {
            deleteDirectory(requestTempDir);
            release(slot);
        }
    }

    private static void writeClasses(Path dir, Map<String, byte[]> classes, SandboxUser user) throws IOException {
        for (Map.Entry<String, byte[]> entry : classes.entrySet()) {
            Path file = dir.resolve(entry.getKey()).normalize();
            if (!file.startsWith(dir)) {
                throw new IOException("Bad class name");
            }
            Files.createDirectories(file.getParent());
            Files.write(file, entry.getValue());
        }
        if (user != null) {
            // Readable for this run's user alone, and writable for nobody but the server.
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-x---"));
            Files.setAttribute(dir, "unix:gid", user.uid);
        }
    }

    private ResponseEntity<Map<String, Object>> busy(String message) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "5")
                .body(formatMessage("error", message).getBody());
    }

    @Override
    public ResponseEntity<Map<String, Object>> check(String javaCode) {
        ResponseEntity<Map<String, Object>> refusal = refuse(javaCode, null);
        if (refusal != null) {
            return refusal;
        }
        boolean acquired = false;
        try {
            acquired = checkSlots.tryAcquire(CHECK_WAIT, TimeUnit.SECONDS);
            if (!acquired) {
                return busy("The server is busy. Please retry in a few seconds.");
            }
            CompileWorker.Result checked = compilers.submit(CompileWorker.CHECK,
                    Objects.requireNonNullElse(extractClassName(javaCode), "Main"), javaCode);
            if (checked.failed()) {
                return formatMessage(HttpStatus.UNPROCESSABLE_ENTITY, "error", "The code could not be checked.");
            }
            List<Map<String, Object>> problems = new ArrayList<>();
            for (CompileWorker.Problem found : checked.problems()) {
                Map<String, Object> problem = new LinkedHashMap<>();
                problem.put("severity", found.severity());
                problem.put("line", found.line());
                problem.put("column", found.column());
                if (found.endColumn() > 0) {
                    problem.put("endColumn", found.endColumn());
                }
                problem.put("message", found.message());
                problems.add(problem);
            }
            return ResponseEntity.ok(Map.of("problems", problems));
        } catch (TimeoutException e) {
            return busy("The server is busy. Please retry in a few seconds.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return busy("The server is restarting. Please retry in a few seconds.");
        } finally {
            if (acquired) {
                checkSlots.release();
            }
        }
    }

    static void deleteDirectory(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        } catch (IOException ignored) {
            // Best effort: the OS temp cleaner gets whatever is left.
        }
    }
}
