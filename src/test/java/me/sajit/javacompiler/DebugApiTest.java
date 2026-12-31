package me.sajit.javacompiler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@AutoConfigureMockMvc
class DebugApiTest {
    @Autowired
    private MockMvc mvc;
    private final ObjectMapper json = new ObjectMapper();

    private JsonNode answer;
    private String trace;
    private final List<JsonNode> steps = new ArrayList<>();

    private void debug(String code, String stdin, Integer... breakpoints) throws Exception {
        String body = mvc.perform(post("/api/debug").header("CF-Connecting-IP", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("code", code, "stdin", stdin, "breakpoints", breakpoints))))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        answer = json.readTree(body);
        trace = answer.path("trace").asText();
        steps.clear();
        for (String line : trace.lines().toList()) {
            JsonNode record = json.readTree(line);
            if (record.has("frames")) {
                steps.add(record);
            }
        }
    }

    private int line(int step) {
        return steps.get(step).at("/frames/0/line").asInt();
    }

    private void assertTrace(String... wanted) {
        for (String w : wanted) {
            assertTrue(trace.contains(w), () -> w + " is not in\n" + trace + answer);
        }
    }

    private static final String FACTORIAL = """
            import java.util.*;

            public class Main {
                static Map<Integer, Integer> memo = new TreeMap<>();

                static int fact(int n) {
                    if (n < 2) {
                        return 1;
                    }

                    int r = n * fact(n - 1);
                    memo.put(n, r);
                    return r;
                }

                public static void main(String[] args) {
                    int n = new Scanner(System.in).nextInt();
                    System.out.println("got " + fact(n));
                }
            }
            """;

    @Test
    void recordsCallsVariablesAndOutput() throws Exception {
        debug(FACTORIAL, "3");
        assertEquals("success", answer.path("status").asText(), answer::toString);
        assertEquals("got 6", answer.path("output").asText().trim());
        assertTrace("\"depth\":4", "[\"n\",\"1\"]", "\"fn\":\"Main.fact\"", "[\"Main.memo\",\"{2=2, 3=6}\"]", "\"lines\":[4,");
        assertEquals(answer.path("output").asText().getBytes(StandardCharsets.UTF_8).length, steps.getLast().path("out").asInt());
    }

    @Test
    void startsAtTheFirstBreakpoint() throws Exception {
        debug(FACTORIAL, "3", 8);
        assertEquals(8, line(0));
        assertTrace("[\"n\",\"1\"]", "[\"n\",\"3\"]");
        debug(FACTORIAL, "3", 10); // An empty line stands for the next one with code.
        assertEquals(11, line(0));
    }

    @Test
    void readsValuesFromTheInside() throws Exception {
        debug("""
                import java.util.*;
                class Node { int val; Node next; Node(int v) { val = v; } public String toString() { System.out.println("called"); return ""; } }
                enum Color { RED, GREEN }
                record Point(int x, int y) {}
                public class Main {
                    public static void main(String[] args) {
                        Node node = new Node(1); node.next = new Node(2); node.next.next = node;
                        int[][] grid = {{1, 2}, {3}};
                        List<String> list = new ArrayList<>(List.of("a", "b\\"c"));
                        Map<String, Integer> map = new HashMap<>(Map.of("k", 1));
                        Deque<Integer> deque = new ArrayDeque<>(); deque.push(2); deque.push(1);
                        LinkedList<Integer> linked = new LinkedList<>(List.of(1, 2, 3));
                        Map<Character, Integer> ordered = new LinkedHashMap<>(); ordered.put('z', 1); ordered.put('a', 2);
                        Set<Integer> set = new TreeSet<>(List.of(3, 1, 2));
                        StringBuilder sb = new StringBuilder("h\\u00e9\\u4f60");
                        Color color = Color.GREEN; Point point = new Point(1, 2);
                        List<Integer> small = List.of(1), pair = List.of(1, 2), three = Arrays.asList(1, null, 3);
                        PriorityQueue<Integer> heap = new PriorityQueue<>(List.of(3, 1)); double half = 0.5; char c = 'x';
                        Object none = null; Runnable run = () -> {}; long big = 1L << 40;
                        System.out.println("end");
                    }
                }
                """, "");
        assertTrace("[\"node\",\"Node{val=1, next=Node{val=2, next=\u2026}}\"]", "[\"grid\",\"[[1, 2], [3]]\"]", "[\"map\",\"{\\\"k\\\"=1}\"]",
                "[\"deque\",\"[1, 2]\"]", "[\"linked\",\"[1, 2, 3]\"]", "[\"ordered\",\"{'z'=1, 'a'=2}\"]", "[\"set\",\"{1, 2, 3}\"]",
                "[\"sb\",\"\\\"h\u00e9\u4f60\\\"\"]", "[\"color\",\"GREEN\"]", "[\"point\",\"Point{x=1, y=2}\"]", "[\"small\",\"[1]\"]", "[\"pair\",\"[1, 2]\"]",
                "[\"three\",\"[1, null, 3]\"]", "[\"heap\",\"[1, 3]\"]", "[\"half\",\"0.5\"]", "[\"c\",\"'x'\"]", "[\"none\",\"null\"]", "[\"run\",\"<lambda>\"]", "[\"big\",\"1099511627776\"]");
        assertEquals("end", answer.path("output").asText().trim());
    }

    @Test
    void runsOnWithoutRecordingPastTheLimit() throws Exception {
        debug("class Main { public static void main(String[] a) {\n long n = 0;\n for (int i = 0; i < 100000; i++) {\n n += i;\n }\n System.out.println(n);\n } }", "");
        assertEquals("4999950000", answer.path("output").asText().trim(), answer.path("errors")::toString);
        assertTrace("{\"stop\":\"");
        assertTrue(steps.size() > 1000, () -> "only " + steps.size() + " steps");
    }

    @Test
    void reportsCrashesAndCompileErrors() throws Exception {
        debug("class Main { public static void main(String[] a) {\n int[] x = {1};\n x[1] = 2;\n } }", "");
        assertEquals(1, answer.path("exitCode").asInt());
        assertTrue(answer.path("output").asText().contains("ArrayIndexOutOfBounds"), answer::toString);
        assertEquals(3, line(steps.size() - 1));
        debug("class Main {\n int x = ;\n}", "");
        assertEquals("compile", answer.path("phase").asText());
        assertEquals(2, answer.at("/errors/0/line").asInt());
    }

    @Test
    void aTimeOutKeepsTheRecording() throws Exception {
        debug("class Main { public static void main(String[] a) throws Exception {\n System.out.println(\"step\");\n Thread.sleep(60000);\n } }", "");
        assertTrue(answer.path("timedOut").asBoolean());
        assertEquals("step", answer.path("output").asText().trim());
        assertEquals(2, steps.size());
    }
}
