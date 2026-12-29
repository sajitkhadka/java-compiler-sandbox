package me.sajit.javacompiler;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class CompilerApiTest {

    private static final String HELLO =
            "public class Main { public static void main(String[] a) { System.out.println(\"Hello, World!\"); } }";

    @Autowired
    private MockMvc mvc;
    private final ObjectMapper json = new ObjectMapper();

    /** Each call uses its own client IP so tests never share a rate-limit bucket. */
    private ResultActions compile(Map<String, String> body, String ip) throws Exception {
        return mvc.perform(post("/api/compile")
                .header("CF-Connecting-IP", ip)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private ResultActions compile(Map<String, String> body) throws Exception {
        return compile(body, UUID.randomUUID().toString());
    }

    @Test
    void runsHelloWorld() throws Exception {
        compile(Map.of("code", HELLO))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.message").value("Hello, World!"));
    }

    @Test
    void reportsCompileErrorWithLineNumber() throws Exception {
        String code = "public class Main {\n public static void main(String[] a) {\n int x = ;\n }\n}";
        compile(Map.of("code", code))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("error"))
                .andExpect(jsonPath("$.errors[0].line").value(3));
    }

    @Test
    void feedsInputToStdin() throws Exception {
        String code = "import java.util.Scanner; public class Main { public static void main(String[] a) {"
                + " Scanner s = new Scanner(System.in); System.out.println(s.nextInt() + s.nextInt()); } }";
        compile(Map.of("code", code, "input", "2 3"))
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.message").value("5"));
    }

    @Test
    void reportsRuntimeExceptionAsError() throws Exception {
        String code = "public class Main { public static void main(String[] a) { throw new IllegalStateException(\"boom\"); } }";
        compile(Map.of("code", code))
                .andExpect(jsonPath("$.status").value("error"))
                .andExpect(jsonPath("$.errors[0].message").value(org.hamcrest.Matchers.containsString("boom")));
    }

    @Test
    void timesOutInfiniteLoop() throws Exception {
        String code = "public class Main { public static void main(String[] a) { while (true) {} } }";
        compile(Map.of("code", code))
                .andExpect(jsonPath("$.status").value("error"))
                .andExpect(jsonPath("$.errors[0].message").value("Execution timed out"));
    }

    @Test
    void largeOutputDoesNotHangAndIsTruncated() throws Exception {
        String code = "public class Main { public static void main(String[] a) {"
                + " for (int i = 0; i < 200000; i++) System.out.println(\"line \" + i); } }";
        compile(Map.of("code", code))
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("output truncated")));
    }

    @Test
    void picksPublicClassEvenWhenHelperComesFirst() throws Exception {
        String code = "class Helper { static int one() { return 1; } }\n"
                + "public class Main { public static void main(String[] a) { System.out.println(Helper.one()); } }";
        compile(Map.of("code", code))
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.message").value("1"));
    }

    @Test
    void runsTheClassWithMainWhateverComesFirst() throws Exception {
        String main = "class Solution { public static void main(String[] a) { System.out.println(new ListNode(7).val); } }\n";
        String node = "class ListNode { int val; ListNode(int v) { val = v; } static void main() {} }\n";
        String rec = "record Pair(int a, int b) {}\n";
        for (String code : new String[]{node + rec + main, main + node, "public " + node + main}) {
            compile(Map.of("code", code))
                    .andExpect(jsonPath("$.status").value("success"))
                    .andExpect(jsonPath("$.message").value("7"));
        }
    }

    @Test
    void firstClassWinsWhenSeveralHaveMain() throws Exception {
        String code = "class A { public static void main(String[] a) { System.out.println(\"A\"); } }\n"
                + "class B { public static void main(String[] a) { System.out.println(\"B\"); } }";
        compile(Map.of("code", code)).andExpect(jsonPath("$.message").value("A"));
        compile(Map.of("code", code.replace("class B", "public class B"))).andExpect(jsonPath("$.message").value("B"));
    }

    @Test
    void childProcessDoesNotInheritServerEnvironment() throws Exception {
        String code = "public class Main { public static void main(String[] a) {"
                + " System.out.println(System.getenv().keySet().stream().noneMatch(k -> k.equalsIgnoreCase(\"JAVA_HOME\")"
                + " || k.equalsIgnoreCase(\"USERNAME\") || k.equalsIgnoreCase(\"HOME\") || k.equalsIgnoreCase(\"USERPROFILE\"))); } }";
        compile(Map.of("code", code))
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.message").value("true"));
    }

    @Test
    void rawStdinKeepsLinesIntactAndSkipsInputCounting() throws Exception {
        String code = "import java.util.Scanner; public class Main { public static void main(String[] a) {"
                + " Scanner s = new Scanner(System.in); while (s.hasNextLine()) System.out.println(\"[\" + s.nextLine() + \"]\");"
                + " if (a.length > 0) s.nextInt(); } }";
        compile(Map.of("code", code, "stdin", "hello big world\n\n  caf\u00e9"))
                .andExpect(jsonPath("$.status").value("success"))
                .andExpect(jsonPath("$.stdout").value(org.hamcrest.Matchers.matchesRegex(
                        "\\[hello big world]\\R\\[]\\R\\[  caf.+]\\R")));
        compile(Map.of("code", code, "stdin", ""))
                .andExpect(jsonPath("$.status").value("success"));
    }

    @Test
    void separatesStreamsAndReportsExitCode() throws Exception {
        String code = "public class Main { public static void main(String[] a) {"
                + " System.out.print(\"out \\u2713\"); System.err.print(\"err\"); System.exit(3); } }";
        compile(Map.of("code", code))
                .andExpect(jsonPath("$.status").value("error"))
                .andExpect(jsonPath("$.phase").value("run"))
                .andExpect(jsonPath("$.stdout").value("out \u2713"))
                .andExpect(jsonPath("$.stderr").value("err"))
                .andExpect(jsonPath("$.exitCode").value(3))
                .andExpect(jsonPath("$.durationMs").isNumber());
    }

    @Test
    void timeoutKeepsOutputPrintedBeforeTheDeadline() throws Exception {
        String code = "public class Main { public static void main(String[] a) { System.out.println(\"started\"); while (true) {} } }";
        compile(Map.of("code", code))
                .andExpect(jsonPath("$.timedOut").value(true))
                .andExpect(jsonPath("$.errors[0].message").value("Execution timed out"))
                .andExpect(jsonPath("$.stdout").value(org.hamcrest.Matchers.startsWith("started")));
    }

    /** Printing up to the deadline races the kill against the output readers (it used to surface as "Stream closed" on Linux). */
    @Test
    void timeoutWhilePrintingIsStillReportedAsTimeout() throws Exception {
        String code = "public class Main { public static void main(String[] a) { String s = \"x\".repeat(8000); while (true) System.out.println(s); } }";
        compile(Map.of("code", code))
                .andExpect(jsonPath("$.errors[0].message").value("Execution timed out"))
                .andExpect(jsonPath("$.timedOut").value(true))
                .andExpect(jsonPath("$.stdout").value(org.hamcrest.Matchers.containsString("output truncated")));
    }

    /** The orphan is no longer a descendant of the killed program and keeps its stdout pipe open. */
    @Test
    void timeoutWithOrphanedGrandchildKeepsOutput() throws Exception {
        String code = """
                public class Main {
                    static void spawn(String mode) throws Exception {
                        new ProcessBuilder("java", "-cp", System.getProperty("java.class.path"), "Main", mode).inheritIO().start();
                    }
                    public static void main(String[] a) throws Exception {
                        if (a.length == 0) { System.out.println("started"); spawn("middle"); while (true) Thread.sleep(100); }
                        if (a[0].equals("middle")) spawn("orphan"); else Thread.sleep(9000);
                    }
                }
                """;
        compile(Map.of("code", code))
                .andExpect(jsonPath("$.errors[0].message").value("Execution timed out"))
                .andExpect(jsonPath("$.stdout").value(org.hamcrest.Matchers.startsWith("started")));
    }

    @Test
    void compileErrorColumnCountsTabsAsOne() throws Exception {
        String code = "public class Main {\n\tpublic static void main(String[] a) {\n\t\tfoo();\n\t}\n}";
        compile(Map.of("code", code))
                .andExpect(jsonPath("$.phase").value("compile"))
                .andExpect(jsonPath("$.errors[0].line").value(3))
                .andExpect(jsonPath("$.errors[0].column").value(3));
    }

    @Test
    void rejectsOversizedStdin() throws Exception {
        compile(Map.of("code", HELLO, "stdin", "x".repeat(CompilerService.MAX_STDIN_CHARS + 1)))
                .andExpect(status().isPayloadTooLarge());
    }

    private ResultActions check(String code) throws Exception {
        return mvc.perform(post("/api/check").header("CF-Connecting-IP", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("code", code))));
    }

    @Test
    void checkReportsErrorRangeWithoutRunning() throws Exception {
        check("public class Main {\n    int x = \"text\";\n}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.problems.length()").value(1))
                .andExpect(jsonPath("$.problems[0].severity").value("error"))
                .andExpect(jsonPath("$.problems[0].line").value(2))
                .andExpect(jsonPath("$.problems[0].column").value(13))
                .andExpect(jsonPath("$.problems[0].endColumn").value(19));
    }

    @Test
    void checkReportsWarningsAndAcceptsCleanCode() throws Exception {
        check("import java.util.*; class Main { List items = null; }")
                .andExpect(jsonPath("$.problems[0].severity").value("warning"));
        check(HELLO).andExpect(status().isOk()).andExpect(jsonPath("$.problems").isEmpty());
        check(" ").andExpect(status().isBadRequest());
    }

    @Test
    void acceptsTheSitesOwnOriginsAndRefusesOthers() throws Exception {
        for (String host : new String[]{"jvmpad.com", "www.jvmpad.com", "java-sandbox.sajitkhadka.com"}) {
            mvc.perform(post("http://" + host + "/api/check").header("Origin", "https://" + host)
                            .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("code", HELLO))))
                    .andExpect(status().isOk());
        }
        mvc.perform(post("http://jvmpad.com/api/check").header("Origin", "https://example.com")
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("code", HELLO))))
                .andExpect(status().isForbidden());
    }

    @Test
    void rejectsMissingCode() throws Exception {
        compile(Map.of("input", "x")).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsCodeWithoutClass() throws Exception {
        compile(Map.of("code", "int x = 1;")).andExpect(status().isBadRequest());
    }

    @Test
    void rejectsOversizedCode() throws Exception {
        String code = HELLO + " ".repeat(CompilerService.MAX_CODE_CHARS);
        compile(Map.of("code", code)).andExpect(status().isPayloadTooLarge());
    }

    @Test
    void rejectsHugeBodiesAndHugeClasses() throws Exception {
        compile(Map.of("code", HELLO, "input", "x".repeat(RequestSizeLimit.MAX_BODY_BYTES))).andExpect(status().isPayloadTooLarge());
        // Each nested finally block is copied into every exit, so these 20 KB become 3.5 MB of class file.
        StringBuilder code = new StringBuilder("public class Main {\n");
        for (int m = 0; m < 100; m++) {
            code.append("static void m").append(m).append("(int i) {").append("try { i++; } finally {".repeat(8)).append("i++;").append("}".repeat(8)).append("}\n");
        }
        compile(Map.of("code", code + "public static void main(String[] a) {} }"))
                .andExpect(jsonPath("$.errors[0].message").value(org.hamcrest.Matchers.containsString("too large")));
    }

    @Test
    void rateLimitsPerClientAndSendsHeaders() throws Exception {
        String ip = UUID.randomUUID().toString();
        // A bad request is still counted, and is cheap to serve.
        for (int i = 0; i < 30; i++) {
            compile(Map.of("input", "x"), ip).andExpect(status().isBadRequest());
        }
        compile(Map.of("input", "x"), ip)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"));
        // A different client is unaffected.
        compile(Map.of("input", "x")).andExpect(status().isBadRequest())
                .andExpect(header().exists("X-RateLimit-Remaining"));
    }

    @Test
    void clientIpPrefersCloudflareHeaderThenFirstForwardedEntry() {
        assertEquals("1.1.1.1", CompilerController.clientIp("1.1.1.1", "9.9.9.9"));
        assertEquals("2.2.2.2", CompilerController.clientIp(null, "2.2.2.2, 10.0.0.1"));
        assertEquals("UNKNOWN", CompilerController.clientIp(" ", null));
    }

    @Test
    void extractsClassNames() {
        assertEquals("Main", CompilerService.extractClassName("class A {} public class Main {}"));
        assertEquals("Real", CompilerService.extractClassName("// class Fake\n/* class Fake2 */ class Real {}"));
        assertNull(CompilerService.extractClassName("int x;"));
    }
}
