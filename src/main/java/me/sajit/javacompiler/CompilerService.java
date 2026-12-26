package me.sajit.javacompiler;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;

import javax.lang.model.element.Modifier;
import javax.tools.*;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Service
public class CompilerService {
    static final int MAX_CODE_CHARS = 64 * 1024;
    static final int MAX_OUTPUT_CHARS = 64 * 1024;
    static final int MAX_STDIN_CHARS = 64 * 1024;
    private static final int MAX_INPUT_COUNT = 100;
    private static final int MAX_CONCURRENT_RUNS = 4;
    private static final int MAX_CONCURRENT_CHECKS = 2;
    private static final int TIMEOUT = 5; //sec
    private static final int READER_JOIN_TIMEOUT = 2; //sec
    private static final int KILLED_READER_JOIN_MILLIS = 500;
    // Only what the JVM needs to start; everything else in the server's environment is withheld from user code.
    private static final Set<String> SAFE_ENV = Set.of("PATH", "SYSTEMROOT", "TEMP", "TMP", "TMPDIR");

    // One cheap virtual thread per stdin writer / output reader; the semaphore bounds how many exist.
    private static final ExecutorService EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore runSlots = new Semaphore(MAX_CONCURRENT_RUNS);
    // Separate from the run slots, so people typing never keep others from running.
    private final Semaphore checkSlots = new Semaphore(MAX_CONCURRENT_CHECKS);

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

    /**
     * The class to start: {@code fileClass} when it has a static main, else the first top-level type that does, so a
     * helper such as ListNode can come before the class with main. Falls back to {@code fileClass}, whose missing main
     * the JVM then reports.
     */
    private static String findMainClass(JavaCompiler compiler, StandardJavaFileManager fileManager, Path sourceFile,
                                        String fileClass) throws IOException {
        JavacTask task = (JavacTask) compiler.getTask(null, fileManager, new DiagnosticCollector<>(), null, null,
                fileManager.getJavaFileObjects(sourceFile.toFile()));
        List<String> withMain = new ArrayList<>();
        for (CompilationUnitTree unit : task.parse()) {
            for (Tree type : unit.getTypeDecls()) {
                if (type instanceof ClassTree declared && declared.getMembers().stream().anyMatch(CompilerService::isMain)) {
                    withMain.add(declared.getSimpleName().toString());
                }
            }
        }
        return withMain.isEmpty() || withMain.contains(fileClass) ? fileClass : withMain.getFirst();
    }

    private static boolean isMain(Tree member) {
        return member instanceof MethodTree method && method.getName().contentEquals("main")
                && method.getParameters().size() == 1
                && method.getModifiers().getFlags().contains(Modifier.STATIC);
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

    private ResponseEntity<Map<String, Object>> formatMessage(HttpStatus httpStatus, String status, String message) {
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

    private ResponseEntity<Map<String, Object>> formatMessage(String status, String message) {
        return formatMessage(HttpStatus.OK, status, message);
    }

    /**
     * Drains a stream completely but keeps only the first {@code MAX_OUTPUT_CHARS} chars, so a chatty program can neither
     * block on a full pipe nor exhaust our heap. What has arrived so far can be read even while the drain is stuck or failed.
     */
    private static final class CappedOutput {
        private final StringBuilder sb = new StringBuilder();
        private boolean truncated;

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
            int room = MAX_OUTPUT_CHARS - sb.length();
            if (room > 0) {
                sb.append(buf, 0, Math.min(n, room));
            }
            if (n > room) {
                truncated = true;
            }
        }

        synchronized String text() {
            return truncated ? sb + "\n... output truncated at " + MAX_OUTPUT_CHARS + " characters" : sb.toString();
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

    private ResponseEntity<Map<String, Object>> execute(Path executionDir, String className, String stdin) {
        Process process = null;
        try {
            ProcessBuilder processBuilder = new ProcessBuilder("java", "-Xmx128m", "-Xss512k", "-XX:+ExitOnOutOfMemoryError",
                    "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                    "-cp", executionDir.toString(), className);
            // The submitted program must not see the server's environment (tokens, credentials, config).
            Map<String, String> env = processBuilder.environment();
            env.keySet().removeIf(name -> !SAFE_ENV.contains(name.toUpperCase(Locale.ROOT)));
            long startedAt = System.nanoTime();
            process = processBuilder.start();
            final Process proc = process;

            // Start the readers first: if they only start after the process exits, anything beyond the pipe buffer deadlocks it.
            CappedOutput stdout = new CappedOutput();
            CappedOutput stderr = new CappedOutput();
            Future<Void> outputFuture = EXECUTOR.submit(() -> stdout.drain(proc.getInputStream()));
            Future<Void> errorFuture = EXECUTOR.submit(() -> stderr.drain(proc.getErrorStream()));
            EXECUTOR.submit(() -> {
                try (OutputStream processInput = proc.getOutputStream()) {
                    processInput.write(stdin.getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // The program exited without reading all of its input.
                }
            });

            boolean timedOut = !process.waitFor(TIMEOUT, TimeUnit.SECONDS);
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            if (timedOut) {
                // Kill through the handle: on Linux, Process.destroyForcibly() also closes our end of the pipes under the readers.
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.toHandle().destroyForcibly();
                for (Future<Void> reader : List.of(outputFuture, errorFuture)) {
                    try {
                        reader.get(KILLED_READER_JOIN_MILLIS, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException | ExecutionException ignored) {
                        // An orphaned grandchild can hold the pipe open; report what has arrived so far.
                    }
                }
                return runResult(formatMessage("error", "Execution timed out"), stdout.text(), stderr.text(), null, true, durationMs);
            }

            outputFuture.get(READER_JOIN_TIMEOUT, TimeUnit.SECONDS);
            errorFuture.get(READER_JOIN_TIMEOUT, TimeUnit.SECONDS);
            String output = stdout.text();
            String error = stderr.text();
            String combinedOutput = (output + error).trim();

            int exitCode = process.exitValue();
            ResponseEntity<Map<String, Object>> base = exitCode != 0
                    ? formatMessage("error", combinedOutput.isEmpty() ? "Execution failed" : combinedOutput)
                    : ResponseEntity.ok(Map.of(
                            "status", "success",
                            "message", combinedOutput.isEmpty() ? "No output" : combinedOutput));
            return runResult(base, output, error, exitCode, false, durationMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return formatMessage("error", "Execution interrupted");
        } catch (Exception e) {
            return formatMessage("error", e.getMessage());
        } finally {
            if (process != null) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    /**
     * @param inputStr legacy whitespace-separated values, checked against the reads found in the source
     * @param stdin    raw standard input, passed through untouched; wins over {@code inputStr} when present
     */
    public ResponseEntity<Map<String, Object>> compile(String javaCode, String inputStr, String stdin) {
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
        String className = extractClassName(javaCode);
        if (className == null) {
            return formatMessage(HttpStatus.BAD_REQUEST, "error", "No class declaration found in the code.");
        }

        if (stdin == null) {
            Map<String, Object> validationResult = validateInputArguments(javaCode, inputStr);
            if (!(boolean) validationResult.get("isValid")) {
                return ResponseEntity.ok(Map.of(
                        "status", "error",
                        "errors", validationResult.get("errors")
                ));
            }
        }

        if (!runSlots.tryAcquire()) {
            ResponseEntity<Map<String, Object>> busy = formatMessage(HttpStatus.SERVICE_UNAVAILABLE, "error",
                    "The server is busy running other programs. Please retry in a few seconds.");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.RETRY_AFTER, "5")
                    .body(busy.getBody());
        }

        Path requestTempDir = null;
        try {
            requestTempDir = Files.createTempDirectory("java-compiler-request-");
            Path sourceFile = requestTempDir.resolve(className + ".java");
            Files.writeString(sourceFile, javaCode);

            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            if (compiler == null) {
                return formatMessage("error", "No Java compiler available: run the server on a JDK, not a JRE.");
            }
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            boolean compilationSuccess;
            String mainClass = className;
            try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(diagnostics, null, null)) {
                Iterable<? extends JavaFileObject> compilationUnits = fileManager.getJavaFileObjects(sourceFile.toFile());
                compilationSuccess = compiler.getTask(null, fileManager, diagnostics,
                        List.of("-d", requestTempDir.toString()), null, compilationUnits).call();
                if (compilationSuccess) {
                    mainClass = findMainClass(compiler, fileManager, sourceFile, className);
                }
            }

            if (!compilationSuccess) {
                List<Map<String, Object>> errorDetails = new ArrayList<>();
                for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
                    Map<String, Object> errorInfo = new HashMap<>();
                    long lineNumber = diagnostic.getLineNumber();
                    if (lineNumber > 0) {
                        errorInfo.put("line", (int) lineNumber);
                        errorInfo.put("column", columnOf(javaCode, diagnostic.getPosition()));
                    }
                    errorInfo.put("message", diagnostic.getMessage(null));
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
            return execute(requestTempDir, mainClass, stdin);
        } catch (Exception e) {
            return formatMessage("error", e.getMessage());
        } finally {
            runSlots.release();
            deleteDirectory(requestTempDir);
        }
    }

    /** Reports what javac thinks of the code, warnings included, without generating or running anything. */
    public ResponseEntity<Map<String, Object>> check(String javaCode) {
        if (javaCode == null || javaCode.isBlank()) {
            return formatMessage(HttpStatus.BAD_REQUEST, "error", "The 'code' field is required.");
        }
        if (javaCode.length() > MAX_CODE_CHARS) {
            return formatMessage(HttpStatus.PAYLOAD_TOO_LARGE, "error",
                    "Code is too large: the limit is " + MAX_CODE_CHARS + " characters.");
        }
        if (!checkSlots.tryAcquire()) {
            return formatMessage(HttpStatus.SERVICE_UNAVAILABLE, "error", "The server is busy. Please retry in a few seconds.");
        }
        try {
            String className = Objects.requireNonNullElse(extractClassName(javaCode), "Main");
            JavaFileObject source = new SimpleJavaFileObject(URI.create("string:///" + className + ".java"), JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                    return javaCode;
                }
            };
            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(diagnostics, null, null)) {
                JavacTask task = (JavacTask) compiler.getTask(null, fileManager, diagnostics,
                        List.of("-proc:none", "-implicit:none", "-Xlint:unchecked,deprecation,removal,rawtypes,static,divzero,empty,fallthrough"),
                        null, List.of(source));
                task.analyze();
            }
            List<Map<String, Object>> problems = new ArrayList<>();
            for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
                if (diagnostic.getKind() == Diagnostic.Kind.NOTE || diagnostic.getLineNumber() <= 0) {
                    continue;
                }
                Map<String, Object> problem = new LinkedHashMap<>();
                problem.put("severity", diagnostic.getKind() == Diagnostic.Kind.ERROR ? "error" : "warning");
                problem.put("line", (int) diagnostic.getLineNumber());
                int start = (int) diagnostic.getStartPosition();
                int end = (int) diagnostic.getEndPosition();
                // The whole expression when it fits on one line; otherwise (say, a whole class) just the point javac names.
                if (start >= 0 && start < end && end <= javaCode.length() && javaCode.substring(start, end).indexOf('\n') < 0) {
                    problem.put("column", columnOf(javaCode, start));
                    problem.put("endColumn", columnOf(javaCode, end));
                } else {
                    problem.put("column", columnOf(javaCode, diagnostic.getPosition()));
                }
                problem.put("message", diagnostic.getMessage(null));
                problems.add(problem);
            }
            return ResponseEntity.ok(Map.of("problems", problems));
        } catch (IOException | RuntimeException | StackOverflowError e) {
            // javac itself can fail on pathological code.
            return formatMessage(HttpStatus.UNPROCESSABLE_ENTITY, "error", "The code could not be checked.");
        } finally {
            checkSlots.release();
        }
    }

    /** 1-based column in UTF-16 units. Diagnostic.getColumnNumber() expands tabs, which would not match an editor's position. */
    static int columnOf(String source, long position) {
        if (position < 0 || position > source.length()) {
            return 1;
        }
        int pos = (int) position;
        int lineStart = Math.max(source.lastIndexOf('\n', pos - 1), source.lastIndexOf('\r', pos - 1)) + 1;
        return pos - lineStart + 1;
    }

    private void deleteDirectory(Path dir) {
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
