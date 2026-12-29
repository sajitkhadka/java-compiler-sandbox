package me.sajit.javacompiler;

import org.springframework.http.ResponseEntity;

import java.util.Map;

/** Compiles and runs submitted code: in this process's own sandbox ({@link CompilerService}) or in the runner pod ({@link RemoteRunner}). */
public interface CodeRunner {

    /**
     * @param inputStr legacy whitespace-separated values, checked against the reads found in the source
     * @param stdin    raw standard input, passed through untouched; wins over {@code inputStr} when present
     */
    ResponseEntity<Map<String, Object>> compile(String javaCode, String inputStr, String stdin);

    /** Reports what javac thinks of the code, warnings included, without generating or running anything. */
    ResponseEntity<Map<String, Object>> check(String javaCode);
}
