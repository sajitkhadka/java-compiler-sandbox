package me.sajit.javacompiler;

import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;

/** Compiles and runs submitted code: in this process's own sandbox ({@link CompilerService}) or in the runner pod ({@link RemoteRunner}). */
public interface CodeRunner {

    /**
     * @param inputStr legacy whitespace-separated values, checked against the reads found in the source
     * @param stdin    raw standard input, passed through untouched; wins over {@code inputStr} when present
     */
    ResponseEntity<Map<String, Object>> compile(String javaCode, String inputStr, String stdin);

    /**
     * Runs the program once and records every line it runs, from the start or from the first of the breakpoints it reaches.
     * The answer is that of {@link #compile} with {@code trace}, in the format of docs/debug-trace.md, and {@code output}.
     */
    ResponseEntity<Map<String, Object>> debug(String javaCode, String stdin, List<Integer> breakpoints);

    /** Reports what javac thinks of the code, warnings included, without generating or running anything. */
    ResponseEntity<Map<String, Object>> check(String javaCode);
}
