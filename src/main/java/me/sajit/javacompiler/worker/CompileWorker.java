package me.sajit.javacompiler.worker;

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
import java.util.*;

/**
 * Runs javac in a process of its own, answering requests on stdin/stdout. Hostile source can make javac loop for ever or
 * eat all memory, and a thread cannot be killed; a process can. It stays up between requests because a cold javac is slow.
 * This package may use the JDK only: its class files are copied out and started without the application's libraries.
 */
public final class CompileWorker {
    public static final int COMPILE = 1;
    public static final int CHECK = 2;
    public static final int COMPILE_FOR_DEBUG = 3; // Keeps the names of local variables.
    private static final int MAX_BLOCK = 16 * 1024 * 1024;
    private static final int MAX_CLASS_BYTES = 2 * 1024 * 1024; // Small source can make huge classes.
    private static final int MAX_ITEMS = 10_000;

    /** Columns are 1-based UTF-16 units; 0 means unknown. */
    public record Problem(String severity, int line, int column, int endColumn, String message) {}

    /** {@code failed}: javac itself broke on the code. {@code classes}: relative class file path to content. */
    public record Result(boolean failed, boolean success, List<Problem> problems, String mainClass, Map<String, byte[]> classes) {}

    private CompileWorker() {}

    public static void main(String[] args) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(System.in));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(System.out));
        System.setOut(System.err); // Stdout is the protocol.
        for (int op = in.read(); op != -1; op = in.read()) {
            String className = readString(in);
            String code = readString(in);
            Result result;
            try {
                result = op == CHECK ? check(className, code) : compile(className, code, op == COMPILE_FOR_DEBUG);
            } catch (IOException | RuntimeException | StackOverflowError e) {
                result = new Result(true, false, List.of(), className, Map.of());
            }
            writeResult(out, result);
        }
    }

    public static void writeRequest(DataOutputStream out, int op, String className, String code) throws IOException {
        out.write(op);
        writeString(out, className);
        writeString(out, code);
        out.flush();
    }

    private static void writeResult(DataOutputStream out, Result result) throws IOException {
        out.writeBoolean(result.failed);
        out.writeBoolean(result.success);
        out.writeInt(result.problems.size());
        for (Problem p : result.problems) {
            writeString(out, p.severity);
            out.writeInt(p.line);
            out.writeInt(p.column);
            out.writeInt(p.endColumn);
            writeString(out, p.message);
        }
        writeString(out, result.mainClass);
        out.writeInt(result.classes.size());
        for (Map.Entry<String, byte[]> entry : result.classes.entrySet()) {
            writeString(out, entry.getKey());
            writeBlock(out, entry.getValue());
        }
        out.flush();
    }

    public static Result readResult(DataInputStream in) throws IOException {
        boolean failed = in.readBoolean();
        boolean success = in.readBoolean();
        List<Problem> problems = new ArrayList<>();
        for (int i = checked(in.readInt(), MAX_ITEMS); i > 0; i--) {
            problems.add(new Problem(readString(in), in.readInt(), in.readInt(), in.readInt(), readString(in)));
        }
        String mainClass = readString(in);
        Map<String, byte[]> classes = new LinkedHashMap<>();
        int total = 0;
        for (int i = checked(in.readInt(), MAX_ITEMS); i > 0; i--) {
            String name = readString(in);
            byte[] content = readBlock(in);
            total = checked(total + content.length, MAX_BLOCK);
            classes.put(name, content);
        }
        return new Result(failed, success, problems, mainClass, classes);
    }

    private static int checked(int value, int max) throws IOException {
        if (value < 0 || value > max) {
            throw new IOException("Size out of range: " + value);
        }
        return value;
    }

    private static void writeBlock(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static byte[] readBlock(DataInputStream in) throws IOException {
        byte[] bytes = new byte[checked(in.readInt(), MAX_BLOCK)];
        in.readFully(bytes);
        return bytes;
    }

    private static void writeString(DataOutputStream out, String s) throws IOException {
        writeBlock(out, s.getBytes(StandardCharsets.UTF_8));
    }

    private static String readString(DataInputStream in) throws IOException {
        return new String(readBlock(in), StandardCharsets.UTF_8);
    }

    private static Result compile(String className, String code, boolean debug) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (ClassCollector files = new ClassCollector(compiler.getStandardFileManager(diagnostics, null, null))) {
            JavaFileObject source = new Source(className, code);
            // The class path names nothing that exists, so submitted code sees the JDK and not this worker's classes.
            boolean success = compiler.getTask(null, files, diagnostics,
                    List.of("-proc:none", "-implicit:none", "-classpath", "no-class-path", debug ? "-g" : "-g:source,lines"), null, List.of(source)).call();
            List<Problem> problems = new ArrayList<>();
            if (!success) {
                for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
                    int line = (int) Math.max(0, d.getLineNumber());
                    problems.add(new Problem(severity(d), line, line > 0 ? columnOf(code, d.getPosition()) : 0, 0, d.getMessage(null)));
                }
                return new Result(false, false, problems, className, Map.of());
            }
            Map<String, byte[]> classes = files.classes();
            if (classes.size() > MAX_ITEMS || classes.values().stream().mapToLong(c -> c.length).sum() > MAX_CLASS_BYTES) {
                problems.add(new Problem("error", 0, 0, 0, "The compiled classes are too large: the limit is 2 MB."));
                return new Result(false, false, problems, className, Map.of());
            }
            return new Result(false, true, problems, findMainClass(compiler, files, source, className), classes);
        }
    }

    private static Result check(String className, String code) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        try (StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, null, null)) {
            JavacTask task = (JavacTask) compiler.getTask(null, files, diagnostics,
                    List.of("-proc:none", "-implicit:none", "-classpath", "no-class-path",
                            "-Xlint:unchecked,deprecation,removal,rawtypes,static,divzero,empty,fallthrough"),
                    null, List.of(new Source(className, code)));
            task.analyze();
        }
        List<Problem> problems = new ArrayList<>();
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            if (d.getKind() == Diagnostic.Kind.NOTE || d.getLineNumber() <= 0) {
                continue;
            }
            int start = (int) d.getStartPosition();
            int end = (int) d.getEndPosition();
            // The whole expression when it fits on one line; otherwise (say, a whole class) just the point javac names.
            boolean range = start >= 0 && start < end && end <= code.length() && code.substring(start, end).indexOf('\n') < 0;
            problems.add(new Problem(severity(d), (int) d.getLineNumber(),
                    columnOf(code, range ? start : d.getPosition()), range ? columnOf(code, end) : 0, d.getMessage(null)));
        }
        return new Result(false, true, problems, className, Map.of());
    }

    private static String severity(Diagnostic<?> diagnostic) {
        return diagnostic.getKind() == Diagnostic.Kind.ERROR ? "error" : "warning";
    }

    /**
     * The class to start: {@code fileClass} when it has a static main, else the first top-level type that does, so a
     * helper such as ListNode can come before the class with main. Falls back to {@code fileClass}, whose missing main
     * the JVM then reports.
     */
    private static String findMainClass(JavaCompiler compiler, JavaFileManager files, JavaFileObject source,
                                        String fileClass) throws IOException {
        JavacTask task = (JavacTask) compiler.getTask(null, files, new DiagnosticCollector<>(), List.of("-proc:none"), null, List.of(source));
        List<String> withMain = new ArrayList<>();
        for (CompilationUnitTree unit : task.parse()) {
            for (Tree type : unit.getTypeDecls()) {
                if (type instanceof ClassTree declared && declared.getMembers().stream().anyMatch(CompileWorker::isMain)) {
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

    /** 1-based column in UTF-16 units. Diagnostic.getColumnNumber() expands tabs, which would not match an editor's position. */
    private static int columnOf(String source, long position) {
        if (position < 0 || position > source.length()) {
            return 1;
        }
        int pos = (int) position;
        int lineStart = Math.max(source.lastIndexOf('\n', pos - 1), source.lastIndexOf('\r', pos - 1)) + 1;
        return pos - lineStart + 1;
    }

    private static final class Source extends SimpleJavaFileObject {
        private final String code;

        Source(String className, String code) {
            super(URI.create("string:///" + className + ".java"), Kind.SOURCE);
            this.code = code;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return code;
        }
    }

    /** Keeps class files in memory, so this process needs no writable directory. */
    private static final class ClassCollector extends ForwardingJavaFileManager<StandardJavaFileManager> {
        private final Map<String, ByteArrayOutputStream> outputs = new LinkedHashMap<>();

        ClassCollector(StandardJavaFileManager files) {
            super(files);
        }

        @Override
        public JavaFileObject getJavaFileForOutput(Location location, String className, JavaFileObject.Kind kind, FileObject sibling) {
            String path = className.replace('.', '/') + kind.extension;
            return new SimpleJavaFileObject(URI.create("mem:///classes"), kind) {
                @Override
                public OutputStream openOutputStream() {
                    ByteArrayOutputStream content = new ByteArrayOutputStream();
                    outputs.put(path, content);
                    return content;
                }
            };
        }

        Map<String, byte[]> classes() {
            Map<String, byte[]> classes = new LinkedHashMap<>();
            outputs.forEach((path, content) -> classes.put(path, content.toByteArray()));
            return classes;
        }
    }
}
