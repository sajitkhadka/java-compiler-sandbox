package me.sajit.javacompiler.worker;

import com.sun.jdi.*;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.ListeningConnector;
import com.sun.jdi.event.*;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Runs a program under the JDK's debugger interface and records it: every line that runs, with the call stack and the
 * variables just before it. Started in place of the program, as the same user and within the same limits. The trace goes to
 * stdout, in the format of docs/debug-trace.md, and everything the program prints to stderr. Like {@link CompileWorker}
 * this may use the JDK only.
 *
 * <pre>java DebugRecorder "3,17" java -Xmx128m -cp classes Main</pre>
 */
public final class DebugRecorder {
    // The same limits as in the Go and Python recorders (go-sandbox).
    private static final int MAX_STEPS = 2000;
    private static final int MAX_BYTES = 2 << 20;
    private static final long RECORD_NANOS = 6_000_000_000L; // After this the program runs on at full speed.
    private static final int MAX_FRAMES = 25;
    private static final int MAX_DEPTH = 512;
    private static final int MAX_VARS = 40;
    private static final int CONNECT_MILLIS = 8000;

    private record Variable(String name, String value) {}

    private record Frame(String function, int line, List<Variable> variables) {}

    private final PrintStream trace;
    private final Process program;
    private final VirtualMachine vm;
    private final ValueWriter values = new ValueWriter();
    private final Set<Integer> breakpoints = new TreeSet<>();
    private final long startedAt = System.nanoTime();

    /** The program's own classes, with the places to stop at in each. */
    private final Map<ReferenceType, List<Location>> classes = new LinkedHashMap<>();
    private final Map<ReferenceType, List<Field>> statics = new LinkedHashMap<>();
    private final Set<ReferenceType> initialized = new HashSet<>();
    private final Map<Long, List<Frame>> last = new HashMap<>();
    private long lastThread = -1;
    private List<Variable> lastGlobals;
    private boolean recording;
    private int steps;
    private int bytes;
    private long printed;

    public static void main(String[] args) throws Exception {
        PrintStream trace = new PrintStream(System.out, false, StandardCharsets.UTF_8);
        ListeningConnector connector = Bootstrap.virtualMachineManager().listeningConnectors().stream()
                .filter(c -> c.transport().name().equals("dt_socket")).findFirst().orElseThrow();
        Map<String, Connector.Argument> options = connector.defaultArguments();
        options.get("localAddress").setValue("127.0.0.1");
        options.get("timeout").setValue(String.valueOf(CONNECT_MILLIS));
        // We listen and the program connects, so that there never is a port through which others could control it.
        String address = connector.startListening(options);
        List<String> command = new ArrayList<>(List.of(args).subList(1, args.length));
        command.add(1, "-agentlib:jdwp=transport=dt_socket,server=n,suspend=y,address=127.0.0.1:" + address.substring(address.lastIndexOf(':') + 1));
        Process program = new ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.INHERIT).redirectErrorStream(true).start();
        VirtualMachine vm;
        try {
            vm = connector.accept(options);
        } finally {
            connector.stopListening(options);
        }
        System.exit(new DebugRecorder(trace, program, vm, args[0]).run());
    }

    private DebugRecorder(PrintStream trace, Process program, VirtualMachine vm, String breakpoints) {
        this.trace = trace;
        this.program = program;
        this.vm = vm;
        for (String line : breakpoints.split(",")) {
            if (!line.isEmpty()) {
                this.breakpoints.add(Integer.parseInt(line));
            }
        }
        recording = this.breakpoints.isEmpty();
    }

    private int run() throws Exception {
        Thread pump = new Thread(() -> {
            try {
                while (true) { // A program that prints a lot between two steps must not get stuck on a full pipe.
                    passOnOutput();
                    Thread.sleep(2);
                }
            } catch (InterruptedException | IOException ignored) {
                // The program has ended, and the main thread reads the rest.
            }
        });
        pump.setDaemon(true);
        pump.start();
        try {
            record();
        } catch (VMDisconnectedException ignored) {
            // The program has ended.
        }
        int exitCode = program.waitFor();
        pump.interrupt();
        pump.join();
        Thread rest = new Thread(() -> {
            try {
                program.getInputStream().transferTo(System.err);
            } catch (IOException ignored) {
                // Nothing more to come.
            }
        });
        rest.setDaemon(true);
        rest.start();
        rest.join(500); // Something the program left behind can hold its output open.
        System.err.flush();
        return exitCode;
    }

    private void record() throws InterruptedException, IOException {
        ClassPrepareRequest prepare = vm.eventRequestManager().createClassPrepareRequest();
        for (String jdk : List.of("java.*", "javax.*", "jdk.*", "sun.*", "com.sun.*")) {
            prepare.addClassExclusionFilter(jdk);
        }
        prepare.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        prepare.enable();
        while (true) {
            EventSet events = vm.eventQueue().remove();
            for (Event event : events) {
                if (event instanceof ClassPrepareEvent prepared) {
                    addClass(prepared.referenceType());
                } else if (event instanceof BreakpointEvent stop) {
                    if (!recording) {
                        recording = true;
                        vm.eventRequestManager().deleteAllBreakpoints();
                        classes.values().forEach(this::stopAt);
                    }
                    String reason = steps >= MAX_STEPS ? "steps" : bytes >= MAX_BYTES ? "size"
                            : System.nanoTime() - startedAt > RECORD_NANOS ? "time" : null;
                    if (reason != null) {
                        write("{\"stop\":\"" + reason + "\"}");
                        vm.dispose(); // The program runs on without us.
                        return;
                    }
                    try {
                        step(stop.thread());
                    } catch (IncompatibleThreadStateException | InvalidStackFrameException | ObjectCollectedException ignored) {
                        // This one cannot be looked at.
                    }
                } else if (event instanceof VMDeathEvent || event instanceof VMDisconnectEvent) {
                    events.resume();
                    return;
                }
            }
            events.resume();
        }
    }

    private void addClass(ReferenceType type) throws IOException {
        List<Location> places = new ArrayList<>();
        int first = Integer.MAX_VALUE;
        for (Method method : type.methods()) {
            for (Location l : lines(method)) {
                first = Math.min(first, l.lineNumber());
            }
        }
        boolean isRecord = type instanceof ClassType c && c.superclass() != null && c.superclass().name().equals("java.lang.Record");
        boolean isEnum = type instanceof ClassType c && c.isEnum();
        for (Method method : type.methods()) {
            List<Location> lines = lines(method);
            boolean generated = method.isBridge()
                    || method.isConstructor() && method.bytecodes().length <= 5 // Only calls super().
                    || isEnum && method.isStatic() && Set.of("values", "valueOf", "$values").contains(method.name())
                    || isRecord && !method.isStatic() && lines.size() == 1 && lines.getFirst().lineNumber() == first;
            if (generated) {
                continue;
            }
            int previous = -1;
            for (Location l : lines) {
                if (l.lineNumber() != previous) {
                    places.add(l);
                }
                previous = l.lineNumber();
            }
        }
        classes.put(type, places);
        statics.put(type, type.fields().stream().filter(f -> f.isStatic() && !f.isSynthetic() && !f.isEnumConstant()).toList());
        StringJoiner lines = new StringJoiner(",", "{\"lines\":[", "]}");
        places.stream().map(Location::lineNumber).distinct().sorted().forEach(l -> lines.add(l.toString()));
        write(lines.toString());

        if (recording) {
            stopAt(places);
            return;
        }
        // A line without code means the next one of the class that has some.
        TreeMap<Integer, List<Location>> byLine = new TreeMap<>();
        places.forEach(l -> byLine.computeIfAbsent(l.lineNumber(), x -> new ArrayList<>()).add(l));
        Set<Integer> wanted = new HashSet<>();
        for (int line : breakpoints) {
            if (!byLine.isEmpty() && line >= first && line <= byLine.lastKey()) {
                wanted.add(byLine.ceilingKey(line));
            }
        }
        wanted.forEach(line -> stopAt(byLine.get(line)));
    }

    /** In the order of the code. */
    private static List<Location> lines(Method method) {
        if (method.isAbstract() || method.isNative()) {
            return List.of();
        }
        try {
            return method.allLineLocations().stream().sorted(Comparator.comparingLong(Location::codeIndex)).toList();
        } catch (AbsentInformationException e) {
            return List.of();
        }
    }

    private void stopAt(List<Location> places) {
        EventRequestManager requests = vm.eventRequestManager();
        for (Location place : places) {
            BreakpointRequest request = requests.createBreakpointRequest(place);
            request.setSuspendPolicy(EventRequest.SUSPEND_ALL);
            request.enable();
        }
    }

    private void step(ThreadReference thread) throws IncompatibleThreadStateException, IOException {
        long out = passOnOutput();
        int depth = 0;
        List<Frame> frames = new ArrayList<>();
        for (StackFrame frame : thread.frames(0, Math.min(thread.frameCount(), MAX_DEPTH))) {
            Location at = frame.location();
            if (!classes.containsKey(at.declaringType())) {
                continue;
            }
            depth++;
            if (frames.size() < MAX_FRAMES) {
                frames.add(new Frame(functionName(at), at.lineNumber(), variables(frame)));
            }
        }
        if (frames.isEmpty()) {
            return;
        }
        long id = thread.uniqueID();
        List<Frame> before = last.getOrDefault(id, List.of());
        int keep = 0; // Outermost frames that are the same as in the step before.
        if (id == lastThread) {
            while (keep < Math.min(frames.size(), before.size())
                    && frames.get(frames.size() - 1 - keep).equals(before.get(before.size() - 1 - keep))) {
                keep++;
            }
        }
        last.put(id, frames);
        lastThread = id;

        StringBuilder json = new StringBuilder("{\"out\":").append(out).append(",\"depth\":").append(depth);
        String name = thread.name();
        if (!name.equals("main")) {
            quote(json.append(",\"thread\":"), name.isEmpty() ? "a virtual thread" : name);
        }
        json.append(",\"frames\":[");
        for (int i = 0; i < frames.size() - keep; i++) {
            Frame frame = frames.get(i);
            quote(json.append(i > 0 ? "," : "").append("{\"fn\":"), frame.function).append(",\"line\":").append(frame.line);
            variables(json.append(",\"vars\":"), frame.variables).append('}');
        }
        json.append(']');
        if (keep > 0) {
            json.append(",\"keep\":").append(keep);
        }
        List<Variable> globals = globals();
        if (!globals.equals(lastGlobals)) {
            lastGlobals = globals;
            variables(json.append(",\"globals\":"), globals);
        }
        steps++;
        write(json.append('}').toString());
    }

    private static String functionName(Location at) {
        String type = at.declaringType().name();
        type = type.substring(type.lastIndexOf('.') + 1).replace('$', '.');
        String method = at.method().name();
        if (method.equals("<init>")) {
            return "new " + type;
        }
        if (method.equals("<clinit>")) {
            return type + " static fields";
        }
        if (method.startsWith("lambda$")) {
            return type + ", lambda in " + method.split("\\$")[1];
        }
        return type + "." + method;
    }

    private List<Variable> variables(StackFrame frame) {
        List<Variable> found = new ArrayList<>();
        ObjectReference self = frame.thisObject();
        if (self != null) {
            found.add(new Variable("this", values.write(self)));
        }
        try {
            List<LocalVariable> visible = frame.visibleVariables();
            Map<LocalVariable, Value> all = frame.getValues(visible);
            for (LocalVariable v : visible.subList(0, Math.min(visible.size(), MAX_VARS))) {
                found.add(new Variable(v.name(), values.write(all.get(v))));
            }
        } catch (AbsentInformationException ignored) {
            // A generated method.
        }
        return found;
    }

    private List<Variable> globals() {
        List<Variable> found = new ArrayList<>();
        for (Map.Entry<ReferenceType, List<Field>> entry : statics.entrySet()) {
            ReferenceType type = entry.getKey();
            if (entry.getValue().isEmpty() || !initialized.contains(type) && !type.isInitialized()) {
                continue;
            }
            initialized.add(type);
            Map<Field, Value> all = type.getValues(entry.getValue());
            for (Field f : entry.getValue()) {
                if (found.size() < MAX_VARS) {
                    found.add(new Variable(type.name().replace('$', '.') + "." + f.name(), values.write(all.get(f))));
                }
            }
        }
        return found;
    }

    /** Copies what the program has printed so far, without waiting for more. Returns how much that is in all. */
    private synchronized long passOnOutput() throws IOException {
        InputStream in = program.getInputStream();
        for (int n = in.available(); n > 0; n = in.available()) {
            byte[] some = in.readNBytes(Math.min(n, 1 << 16));
            System.err.write(some);
            printed += some.length;
        }
        System.err.flush();
        return printed;
    }

    /** Each line reaches the server at once, so a program that is stopped at its time limit still leaves its trace. */
    private void write(String line) {
        byte[] data = (line + "\n").getBytes(StandardCharsets.UTF_8);
        bytes += data.length;
        trace.write(data, 0, data.length);
        trace.flush();
    }

    private static StringBuilder variables(StringBuilder json, List<Variable> variables) {
        json.append('[');
        for (int i = 0; i < variables.size(); i++) {
            quote(json.append(i > 0 ? ",[" : "["), variables.get(i).name).append(',');
            quote(json, variables.get(i).value).append(']');
        }
        return json.append(']');
    }

    private static StringBuilder quote(StringBuilder json, String text) {
        json.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                json.append('\\').append(c);
            } else if (c < 0x20 || Character.isSurrogate(c) || c == 0x7f) {
                json.append(String.format("\\u%04x", (int) c)); // A lone surrogate has no UTF-8 form.
            } else {
                json.append(c);
            }
        }
        return json.append('"');
    }
}
