// The editor is Monaco, the one inside VS Code, so brackets, multi-cursor, find, folding and the F1 palette come with it.
const MONACO = "https://cdnjs.cloudflare.com/ajax/libs/monaco-editor/0.52.2/min/";
require.config({ paths: { vs: MONACO + "vs", "monaco-vim": "https://cdn.jsdelivr.net/npm/monaco-vim@0.4.2/dist/monaco-vim" } });
// Browsers refuse to start a worker from another origin, so a same-origin blob imports it.
window.MonacoEnvironment = {
    getWorkerUrl: () => URL.createObjectURL(new Blob(
        ["self.MonacoEnvironment = { baseUrl: '" + MONACO + "' }; importScripts('" + MONACO + "vs/base/worker/workerMain.js');"],
        { type: "text/javascript" }))
};

require(["vs/editor/editor.main"], () => {
    "use strict";
    const $ = id => document.getElementById(id);
    const MAX_CODE_CHARS = 64 * 1024;
    const store = {
        get(key) { try { return localStorage.getItem("jcs." + key); } catch { return null; } },
        set(key, value) { try { localStorage.setItem("jcs." + key, value); } catch { /* storage blocked or full */ } }
    };

    // ---------- Editor ----------
    const EXAMPLES = window.JAVA_EXAMPLES;
    $("editor").replaceChildren();
    const editor = monaco.editor.create($("editor"), {
        value: "",
        language: "java",
        automaticLayout: true,
        fixedOverflowWidgets: true,
        fontFamily: getComputedStyle(document.documentElement).getPropertyValue("--mono"),
        tabSize: 4,
        detectIndentation: false,
        minimap: { enabled: false },
        scrollBeyondLastLine: false,
        padding: { top: 8 },
        bracketPairColorization: { enabled: true },
        guides: { bracketPairs: "active", indentation: true },
        ariaLabel: "Java code. Press Control M to let Tab leave the editor."
    });
    const model = editor.getModel();
    // Monaco defaults to CRLF on Windows; the server, share links and downloads all use LF.
    const getCode = () => model.getValue(monaco.editor.EndOfLinePreference.LF);

    // ---------- Settings ----------
    function setTheme(theme) {
        document.documentElement.dataset.theme = theme;
        monaco.editor.setTheme(theme === "dark" ? "vs-dark" : "vs");
        $("theme").textContent = theme === "dark" ? "Light theme" : "Dark theme";
    }
    setTheme(store.get("theme") || (matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light"));
    $("theme").onclick = () => {
        const next = document.documentElement.dataset.theme === "dark" ? "light" : "dark";
        setTheme(next);
        store.set("theme", next);
    };

    let vimMode = null;
    function setVim(on) {
        $("vim").checked = on;
        if (!on) {
            vimMode?.dispose();
            vimMode = null;
            $("vim-status").textContent = "";
        } else if (!vimMode) {
            require(["monaco-vim"], vim => { if ($("vim").checked && !vimMode) vimMode = vim.initVimMode(editor, $("vim-status")); },
                () => { $("vim").checked = false; toast("Vim keys could not be loaded."); });
        }
    }
    setVim(store.get("vim") === "true");
    $("vim").onchange = () => { store.set("vim", $("vim").checked); setVim($("vim").checked); editor.focus(); };

    let fontSize = Number(store.get("fontSize")) || 14;
    function setFontSize(size) {
        fontSize = Math.min(28, Math.max(10, size));
        document.documentElement.style.setProperty("--code-size", fontSize + "px");
        editor.updateOptions({ fontSize });
        store.set("fontSize", fontSize);
    }
    setFontSize(fontSize);
    $("smaller").onclick = () => setFontSize(fontSize - 1);
    $("larger").onclick = () => setFontSize(fontSize + 1);

    let split = Number(store.get("split")) || 60;
    function setSplit(percent) {
        split = Math.min(80, Math.max(25, percent));
        document.documentElement.style.setProperty("--split", split + "%");
        $("divider").setAttribute("aria-valuenow", Math.round(split));
        store.set("split", split);
    }
    setSplit(split);
    $("divider").onpointerdown = e => { e.preventDefault(); $("divider").setPointerCapture(e.pointerId); };
    $("divider").onpointermove = e => {
        if ($("divider").hasPointerCapture(e.pointerId)) setSplit(e.clientX / innerWidth * 100);
    };
    $("divider").onkeydown = e => {
        if (e.key === "ArrowLeft") setSplit(split - 2);
        if (e.key === "ArrowRight") setSplit(split + 2);
    };

    let toastTimer;
    function toast(message, offerRestore) {
        $("toast").textContent = message;
        if (offerRestore) {
            const button = el("button", "", "Restore my code");
            button.type = "button";
            button.onclick = () => { $("toast").hidden = true; restorePrevious(); };
            $("toast").append(" ", button);
        }
        $("toast").hidden = false;
        clearTimeout(toastTimer);
        toastTimer = setTimeout(() => { $("toast").hidden = true; }, offerRestore ? 10000 : 5000);
    }

    // ---------- Completion ----------
    const SNIPPETS = {
        main: "public static void main(String[] args) {\n    $0\n}",
        psvm: "public static void main(String[] args) {\n    $0\n}",
        sout: "System.out.println($0);",
        souf: "System.out.printf(\"$0%n\");",
        serr: "System.err.println($0);",
        fori: "for (int i = 0; i < $0; i++) {\n    \n}",
        foreach: "for (var item : $0) {\n    \n}",
        ifelse: "if ($0) {\n    \n} else {\n    \n}",
        trycatch: "try {\n    $0\n} catch (Exception e) {\n    e.printStackTrace();\n}",
        scanner: "Scanner in = new Scanner(System.in);$0"
    };
    const KEYWORDS = ("abstract assert boolean break byte case catch char class continue default do double else enum extends "
        + "final finally float for if implements import instanceof int interface long new null package permits private protected "
        + "public record return sealed short static super switch synchronized this throw throws true false try var void volatile "
        + "while yield String Integer Long Double Boolean Character Object Math System Thread Runnable StringBuilder Iterable "
        + "Comparable Exception RuntimeException IllegalArgumentException IllegalStateException Override").split(" ");
    const PACKAGES = {
        "java.util": "ArrayList ArrayDeque Arrays BitSet Collection Collections Comparator Deque HashMap HashSet Iterator "
            + "LinkedHashMap LinkedHashSet LinkedList List Map Objects Optional PriorityQueue Queue Random Scanner Set Stack "
            + "StringJoiner TreeMap TreeSet UUID",
        "java.util.stream": "Collectors IntStream LongStream Stream",
        "java.util.function": "BiConsumer BiFunction BinaryOperator Consumer Function IntFunction Predicate Supplier UnaryOperator",
        "java.util.concurrent": "Callable CompletableFuture ConcurrentHashMap CountDownLatch ExecutorService Executors Future TimeUnit",
        "java.util.concurrent.atomic": "AtomicInteger AtomicLong",
        "java.math": "BigDecimal BigInteger",
        "java.time": "Duration Instant LocalDate LocalDateTime LocalTime",
        "java.io": "BufferedReader IOException InputStreamReader"
    };
    const CLASSES = {};
    for (const [pkg, names] of Object.entries(PACKAGES)) for (const name of names.split(" ")) CLASSES[name] = pkg;
    const MEMBERS = ("add addAll append apply asList charAt clear collect compareTo compute computeIfAbsent contains containsKey "
        + "count distinct entrySet equals filter findFirst flatMap forEach format get getKey getOrDefault getValue hashCode "
        + "hasNext hasNextInt hasNextLine indexOf insert isBlank isEmpty isPresent iterator join keySet length limit map mapToInt "
        + "max merge min next nextDouble nextInt nextLine offer orElse out parseInt peek poll pop print printf println push put "
        + "range rangeClosed reduce remove removeIf repeat replace reverse size sort sorted split startsWith endsWith stream "
        + "strip submit substring sum toArray toCharArray toList toLowerCase toString toUpperCase trim valueOf values").split(" ");

    /** The edit that imports a known class, or none if the code already has or declares it. */
    function importEdits(name) {
        const pkg = CLASSES[name];
        const lines = getCode().split("\n");
        const declared = new RegExp("\\b(class|record|interface|enum)\\s+" + name + "\\b");
        const imported = new RegExp("^\\s*import\\s+(" + pkg.replace(/\./g, "\\.") + "\\.(\\*|" + name + ")|[\\w.]+\\." + name + ")\\s*;");
        if (lines.some(line => declared.test(line) || imported.test(line))) return [];
        const lastImport = lines.findLastIndex(line => /^\s*import\s/.test(line));
        const packageLine = lines.findIndex(line => /^\s*package\s/.test(line));
        const statement = "import " + pkg + "." + name + ";\n";
        const [after, text] = lastImport >= 0 ? [lastImport, statement]
            : packageLine >= 0 ? [packageLine, "\n" + statement]
            : [-1, statement + "\n"];
        return [{ range: new monaco.Range(after + 2, 1, after + 2, 1), text }];
    }

    const Kind = monaco.languages.CompletionItemKind;
    monaco.languages.registerCompletionItemProvider("java", {
        provideCompletionItems(model, position) {
            const word = model.getWordUntilPosition(position);
            const range = new monaco.Range(position.lineNumber, word.startColumn, position.lineNumber, position.column);
            const before = model.getLineContent(position.lineNumber).slice(0, word.startColumn - 1);
            const items = new Map();
            const add = (label, kind, rest) => { if (!items.has(label)) items.set(label, { label, kind, insertText: label, range, ...rest }); };

            if (before.endsWith(".")) {
                MEMBERS.forEach(name => add(name, Kind.Method));
            } else if (!/^\s*(import|package)\s/.test(before)) {
                for (const [name, body] of Object.entries(SNIPPETS)) {
                    add(name, Kind.Snippet, {
                        insertText: body,
                        insertTextRules: monaco.languages.CompletionItemInsertTextRule.InsertAsSnippet,
                        detail: body.split("\n")[0].replace("$0", ""),
                        additionalTextEdits: name === "scanner" ? importEdits("Scanner") : []
                    });
                }
                KEYWORDS.forEach(name => add(name, /^[A-Z]/.test(name) ? Kind.Class : Kind.Keyword));
                for (const name of Object.keys(CLASSES)) add(name, Kind.Class, { detail: CLASSES[name], additionalTextEdits: importEdits(name) });
            }
            // Names already used in the program; the word being typed is not a suggestion for itself.
            const others = model.getValueInRange(new monaco.Range(1, 1, position.lineNumber, word.startColumn)) + " "
                + model.getValueInRange(new monaco.Range(position.lineNumber, position.column, model.getLineCount() + 1, 1));
            for (const name of others.match(/[A-Za-z_$][\w$]+/g) || []) add(name, Kind.Text);
            return { suggestions: [...items.values()] };
        }
    });

    // The light bulb (Ctrl+.) on an unknown class offers its import.
    monaco.languages.registerCodeActionProvider("java", {
        provideCodeActions(model, range, context) {
            const actions = [];
            for (const marker of context.markers) {
                const name = marker.message.match(/symbol:\s+(?:class|variable)\s+([\w$]+)/)?.[1];
                if (!name || !Object.hasOwn(CLASSES, name)) continue;
                const edits = importEdits(name).map(textEdit => ({ resource: model.uri, versionId: undefined, textEdit }));
                if (edits.length) actions.push({
                    title: "Import " + CLASSES[name] + "." + name, kind: "quickfix", isPreferred: true, diagnostics: [marker], edit: { edits }
                });
            }
            return { actions, dispose() {} };
        }
    });

    // ---------- Problems: squiggles, hover, F8, and the count in the status bar ----------
    function showProblems(problems) {
        monaco.editor.setModelMarkers(model, "javac", problems.filter(p => p.line > 0 && p.line <= model.getLineCount()).map(p => {
            const text = model.getLineContent(p.line);
            // javac points just past the end of the line for things like "';' expected": mark the last character instead.
            const start = Math.max(1, Math.min(p.column || 1, text.length));
            const wordEnd = start + Math.max(1, text.slice(start - 1).match(/^[\w$]*/)[0].length);
            return {
                severity: p.severity === "warning" ? monaco.MarkerSeverity.Warning : monaco.MarkerSeverity.Error,
                message: p.message,
                source: "javac",
                startLineNumber: p.line, startColumn: start,
                endLineNumber: p.line, endColumn: p.endColumn > start ? p.endColumn : wordEnd
            };
        }));
        const warnings = problems.filter(p => p.severity === "warning").length;
        const errors = problems.length - warnings;
        const count = (n, noun) => n ? n + " " + noun + (n > 1 ? "s" : "") : "";
        $("problems").textContent = [count(errors, "error"), count(warnings, "warning")].filter(Boolean).join(", ") || "No problems";
        $("problems").disabled = !problems.length;
    }
    $("problems").onclick = () => { editor.focus(); editor.trigger("status", "editor.action.marker.next"); };

    /** Compiles without running a moment after typing stops. Best effort: when the server is busy the old markers stay. */
    let checkTimer;
    async function check() {
        const version = model.getVersionId();
        const code = getCode();
        if (!code.trim()) return showProblems([]);
        try {
            const response = await fetch("/api/check", {
                method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ code })
            });
            if (response.ok && version === model.getVersionId()) showProblems((await response.json()).problems);
        } catch { /* offline: Run reports it */ }
    }
    model.onDidChangeContent(() => {
        clearTimeout(checkTimer);
        checkTimer = setTimeout(check, 600);
    });

    function jumpTo(line, column) {
        editor.setPosition({ lineNumber: line, column: column || 1 });
        editor.revealLineInCenterIfOutsideViewport(line);
        editor.focus();
    }

    // ---------- Output ----------
    function el(tag, className, text) {
        const node = document.createElement(tag);
        if (className) node.className = className;
        if (text !== undefined) node.textContent = text;
        return node;
    }

    function jumpButton(text, line, column) {
        const button = el("button", "jump", text);
        button.type = "button";
        button.onclick = () => jumpTo(line, column);
        return button;
    }

    /** Turns ANSI bold/foreground codes into spans; other escape sequences are dropped. */
    function appendAnsi(parent, text) {
        let bold = false;
        let color = 0;
        text.split(/(\x1b\[[0-9;?]*[A-Za-z])/).forEach((part, i) => {
            if (i % 2 === 0) {
                if (!part) return;
                const className = [bold && "a1", color && "a" + color].filter(Boolean).join(" ");
                parent.append(className ? el("span", className, part) : part);
            } else if (part.endsWith("m")) {
                for (const code of part.slice(2, -1).split(";").map(Number)) {
                    if (code === 0) { bold = false; color = 0; }
                    else if (code === 1) bold = true;
                    else if (code === 22) bold = false;
                    else if (code >= 31 && code <= 36) color = code;
                    else if (code >= 91 && code <= 96) color = code - 60;
                    else if (code === 30 || code === 37 || code === 39) color = 0;
                }
            }
        });
    }

    /** Stack frames from the user's file become links; JDK frames carry a "module/" prefix and are left alone. */
    function appendStderr(parent, text) {
        text.split("\n").forEach((line, i) => {
            if (i) parent.append("\n");
            const frame = line.match(/^(\s+at [^/]*\()([\w$]+\.java:(\d+))(\).*)$/s);
            if (frame) parent.append(frame[1], jumpButton(frame[2], Number(frame[3])), frame[4]);
            else appendAnsi(parent, line);
        });
    }

    function setStatus(text, bad) {
        $("status").textContent = text;
        $("status").className = bad ? "bad" : "";
    }

    function render(data) {
        const output = $("output");
        output.replaceChildren();
        if (data.phase === "run") {
            const time = data.durationMs + " ms";
            setStatus(data.timedOut ? "Stopped: ran too long"
                : data.exitCode === 0 ? "Finished in " + time
                : "Exited with code " + data.exitCode + " after " + time, data.timedOut || data.exitCode !== 0);
            if (data.stdout) appendAnsi(output.appendChild(el("pre", "stdout")), data.stdout);
            if (data.stderr) appendStderr(output.appendChild(el("pre", "stderr")), data.stderr);
            if (!data.stdout && !data.stderr) output.append(el("p", "hint", "The program printed nothing."));
            return;
        }
        const errors = data.errors || [{ message: data.error || "The server sent an unexpected reply." }];
        if (data.phase === "compile") {
            setStatus("Did not compile", true);
        } else {
            setStatus("Did not run", true);
        }
        if (data.phase === "compile") showProblems(errors);
        for (const error of errors) {
            if (error.line > 0) {
                const button = jumpButton("Line " + error.line + ": " + error.message, error.line, error.column);
                button.classList.add("problem");
                output.append(button);
            } else {
                output.append(el("pre", "stderr", error.message));
            }
        }
    }

    /** Sends the program to be run or recorded. Returns the answer, or null after showing what went wrong. */
    async function send(path, extra) {
        const code = getCode();
        if (!code.trim()) {
            render({ errors: [{ message: "Write some Java code first, or pick an example." }] });
            return null;
        }
        const buttons = [$("run"), $("debug-run")].filter(Boolean);
        buttons.forEach(b => { b.disabled = true; });
        setStatus("Running\u2026");
        try {
            const response = await fetch(path, {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ code, stdin: $("stdin").value, ...extra })
            });
            const data = await response.json().catch(() => null);
            return data || { errors: [{ message: "The server replied with HTTP " + response.status + ". Try again in a moment." }] };
        } catch {
            render({ errors: [{ message: "Could not reach the server. Check your connection and try again." }] });
            return null;
        } finally {
            buttons.forEach(b => { b.disabled = false; });
        }
    }

    async function run() {
        if ($("run").disabled) return;
        debug.stop();
        const data = await send("/api/compile");
        if (data) render(data);
    }
    $("run").onclick = run;

    // ---------- Debugger: see debug.js ----------
    const debug = initDebugger({
        monaco, editor, toast,
        language: { globals: "Static fields" },
        request: extra => send("/api/debug", extra),
        onOutput(text) {
            setStatus("so far");
            $("output").replaceChildren();
            if (text) appendAnsi($("output").appendChild(el("pre", "stdout")), text);
        },
        onEnd: () => render(debug.result)
    });
    $("debug-run").onclick = () => debug.start(render);

    // ---------- Files, examples, drafts ----------
    let dirty = false; // the editor holds changes the saved draft does not have
    let loading = false;

    /** Replaces the program, first keeping the current one for "Restore my code". Returns whether there was one worth keeping. */
    function load(code, stdin) {
        if (dirty) saveDraft();
        const previous = { code: getCode(), stdin: $("stdin").value };
        const kept = previous.code.trim() !== "" && previous.code !== code
            && !EXAMPLES.some(e => e.code === previous.code && (e.stdin || "") === previous.stdin);
        if (kept) {
            store.set("previous", JSON.stringify(previous));
            $("restore").hidden = false;
        }
        loading = true;
        model.setValue(code);
        model.setEOL(monaco.editor.EndOfLineSequence.LF);
        editor.setPosition({ lineNumber: 1, column: 1 });
        showProblems([]);
        loading = false;
        $("stdin").value = stdin || "";
        $("output").replaceChildren(el("p", "hint", "Press Run to see the output here."));
        setStatus("");
        debug.clear();
        return kept;
    }

    function restorePrevious() {
        let previous = null;
        try { previous = JSON.parse(store.get("previous")); } catch { /* unreadable: nothing to restore */ }
        if (!previous) return;
        load(previous.code, previous.stdin);
        edited();
        editor.focus();
    }
    $("restore").hidden = !store.get("previous");

    for (const example of EXAMPLES) $("examples").append(new Option(example.name, example.id));
    $("examples").onchange = () => {
        const id = $("examples").value;
        $("examples").selectedIndex = 0;
        if (id === "previous") return restorePrevious();
        const example = EXAMPLES.find(e => e.id === id);
        if (load(example.code, example.stdin)) toast("Example loaded.", true);
        edited();
        editor.focus();
    };

    function save() {
        const code = getCode();
        const bare = code.replace(/\/\/[^\n]*|\/\*[\s\S]*?\*\//g, " ");
        const name = (bare.match(/\bpublic\s+(?:(?:final|abstract|sealed)\s+)*(?:class|record|interface|enum)\s+([\w$]+)/) || bare.match(/\bclass\s+([\w$]+)/) || [, "Main"])[1];
        const link = el("a");
        link.href = URL.createObjectURL(new Blob([code], { type: "text/x-java" }));
        link.download = name + ".java";
        link.click();
        setTimeout(() => URL.revokeObjectURL(link.href), 1000);
    }
    $("save").onclick = save;
    $("open").onclick = () => $("file").click();
    $("file").onchange = async () => {
        const file = $("file").files[0];
        $("file").value = "";
        if (!file) return;
        if (file.size > MAX_CODE_CHARS) return toast("That file is over the 64 KB limit.");
        if (load((await file.text()).replace(/\r\n?/g, "\n"), "")) toast("File opened.", true);
        edited();
    };

    let draftTimer;
    function saveDraft() {
        clearTimeout(draftTimer);
        dirty = false;
        store.set("code", getCode());
        store.set("stdin", $("stdin").value);
    }
    function edited() {
        if (loading) return;
        dirty = true;
        clearTimeout(draftTimer);
        draftTimer = setTimeout(saveDraft, 400);
        // The address no longer describes what is in the editor.
        if (location.hash) history.replaceState(null, "", location.pathname);
    }

    // ---------- Share links: the program lives in the URL fragment, so nothing is stored on the server ----------
    async function pipe(bytes, transform) {
        return new Uint8Array(await new Response(new Blob([bytes]).stream().pipeThrough(transform)).arrayBuffer());
    }
    async function encodeShare(program) {
        const bytes = await pipe(new TextEncoder().encode(JSON.stringify(program)), new CompressionStream("deflate-raw"));
        let binary = "";
        for (const byte of bytes) binary += String.fromCharCode(byte);
        return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
    }
    async function decodeShare(text) {
        const binary = atob(text.replace(/-/g, "+").replace(/_/g, "/"));
        const bytes = await pipe(Uint8Array.from(binary, c => c.charCodeAt(0)), new DecompressionStream("deflate-raw"));
        const program = JSON.parse(new TextDecoder().decode(bytes));
        if (typeof program.code !== "string") throw new Error("not a program");
        return program;
    }

    $("share").onclick = async () => {
        const hash = "#code/" + await encodeShare({ code: getCode(), stdin: $("stdin").value });
        history.replaceState(null, "", hash);
        const long = location.href.length > 8000 ? " It is long, so some chat apps may cut it off." : "";
        try {
            await navigator.clipboard.writeText(location.href);
            toast("Link copied." + long);
        } catch {
            toast("The link is in the address bar, ready to copy." + long);
        }
    };

    async function loadShared() {
        if (!location.hash.startsWith("#code/")) return;
        try {
            const program = await decodeShare(location.hash.slice(6));
            // Not an edit: the saved draft stays as it is until the user changes something.
            if (load(program.code, typeof program.stdin === "string" ? program.stdin : "")) toast("Shared program loaded.", true);
        } catch {
            toast("That share link is damaged or incomplete.");
        }
    }

    // ---------- Keyboard and startup ----------
    document.addEventListener("keydown", e => {
        if (!(e.ctrlKey || e.metaKey) || e.altKey || e.shiftKey) return;
        const action = e.key === "Enter" ? run : e.key.toLowerCase() === "s" ? save : null;
        if (!action) return;
        e.preventDefault();
        e.stopPropagation();
        action();
    }, true);

    editor.onDidChangeCursorPosition(({ position }) => {
        $("position").textContent = "Line " + position.lineNumber + ", column " + position.column;
    });

    const draft = store.get("code");
    if (draft?.trim()) load(draft, store.get("stdin"));
    else load(EXAMPLES[0].code, "");
    loadShared().finally(() => {
        model.onDidChangeContent(edited);
        $("stdin").addEventListener("input", edited);
        addEventListener("hashchange", loadShared);
        addEventListener("pagehide", () => { if (dirty) saveDraft(); });
    });
}, () => {
    document.getElementById("editor").textContent = "The editor could not be loaded. Check your connection and reload the page.";
});
