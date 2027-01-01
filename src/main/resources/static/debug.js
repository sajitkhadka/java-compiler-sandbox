// The debugger: Debug runs the program once on the server, which records every line it runs. Stepping, backwards too, is
// moving through that recording, so nothing runs while someone thinks. The format: docs/debug-trace.md in go-sandbox.
// This file is the same in go-sandbox (web/static/shared) and java-compiler-sandbox (src/main/resources/static).
window.initDebugger = ({ monaco, editor, language, request, onOutput, onEnd, toast }) => {
    const $ = id => document.getElementById(id);
    const model = editor.getModel();

    // ---------- Breakpoints: decorations, so they move with their line when the program is edited ----------
    const marks = editor.createDecorationsCollection();
    let breakpoints = [];
    const lines = () => [...new Set(marks.getRanges().map(r => r.startLineNumber))].sort((a, b) => a - b);
    function setBreakpoints(list) {
        breakpoints = [...new Set(list)].filter(l => l >= 1 && l <= model.getLineCount());
        marks.set(breakpoints.map(line => ({
            range: new monaco.Range(line, 1, line, 1),
            options: {
                isWholeLine: true, glyphMarginClassName: "breakpoint", glyphMarginHoverMessage: { value: "Breakpoint" },
                stickiness: monaco.editor.TrackedRangeStickiness.NeverGrowsWhenTypingAtEdges
            }
        })));
    }
    function toggle(line) {
        const now = lines();
        setBreakpoints(now.includes(line) ? now.filter(l => l !== line) : [...now, line]);
    }
    /** The line whose margin the mouse is on: anywhere left of the code, except on the arrows that fold it. */
    function marginLine({ type, position, detail, element }) {
        const T = monaco.editor.MouseTargetType;
        const margin = [T.GUTTER_GLYPH_MARGIN, T.GUTTER_LINE_NUMBERS, T.GUTTER_LINE_DECORATIONS].includes(type);
        return margin && !detail?.isAfterLines && !/folding/.test(element?.className) ? position.lineNumber : 0;
    }
    const hint = editor.createDecorationsCollection();
    editor.updateOptions({ glyphMargin: true, selectOnLineNumbers: false });
    editor.onMouseDown(e => {
        const line = e.event.leftButton && marginLine(e.target);
        if (!line) return;
        hint.clear();
        toggle(line);
    });
    editor.onMouseMove(e => {
        const line = marginLine(e.target);
        if (!line || lines().includes(line)) hint.clear();
        else if (hint.getRange(0)?.startLineNumber !== line) {
            hint.set([{ range: new monaco.Range(line, 1, line, 1), options: { glyphMarginClassName: "breakpoint-hint" } }]);
        }
    });
    editor.onMouseLeave(() => hint.clear());
    editor.addAction({
        id: "toggle-breakpoint", label: "Toggle Breakpoint", keybindings: [monaco.KeyCode.F9],
        contextMenuGroupId: "navigation", run: () => toggle(editor.getPosition().lineNumber)
    });

    // ---------- Reading a recording ----------
    /** Lines that cannot be read are left out: the recording comes from the program's own process. */
    function parse(text) {
        const trace = { steps: [], code: new Set(), stop: "" };
        const lastFrames = new Map();
        let previous = [], globals = [];
        for (const line of text.split("\n")) {
            let r;
            try { r = JSON.parse(line); } catch { continue; }
            if (Array.isArray(r?.lines)) r.lines.forEach(l => trace.code.add(l));
            else if (r?.stop) trace.stop = String(r.stop);
            else if (Array.isArray(r?.frames)) {
                // "keep" outermost frames are the same as in the step before.
                const frames = r.keep > 0 ? [...r.frames, ...previous.slice(-r.keep)] : r.frames;
                if (!frames.length || !frames.every(f => Array.isArray(f?.vars))) continue;
                const thread = r.thread || "";
                const step = {
                    frames, thread, depth: r.depth, out: r.out, note: r.note || "", line: frames[0].line,
                    before: lastFrames.get(thread) || [], globalsBefore: globals, globals: r.globals || globals
                };
                globals = step.globals;
                previous = frames;
                lastFrames.set(thread, frames);
                trace.steps.push(step);
            }
        }
        return trace;
    }

    // ---------- Moving through it ----------
    let trace = null, at = 0, selected = 0, output = null, ended = null;
    const here = editor.createDecorationsCollection();

    /** Breakpoints on the lines of the recording: one on a line without code counts for the next line with some. */
    function stops() {
        const code = [...trace.code].sort((a, b) => a - b);
        return new Set(lines().map(b => code.find(l => l >= b)));
    }
    /** To the next step that is good. Without one the program has ended, unless only the recording did: then to its last step. */
    function seek(good) {
        const i = trace.steps.findIndex((s, i) => i > at && good(s, i));
        if (i > 0) go(i);
        else if (trace.stop) go(trace.steps.length - 1);
        else finish();
    }
    let finishedAt = -Infinity;
    function finish() {
        finishedAt = performance.now();
        stop();
        editor.focus();
    }
    const sameThread = s => s.thread === trace.steps[at].thread;
    const moves = {
        first: () => go(0),
        back: () => go(at - 1),
        into: () => seek(() => true),
        over: () => { const from = trace.steps[at]; seek(s => sameThread(s) && s.depth <= from.depth || stops().has(s.line)); },
        out: () => { const from = trace.steps[at]; seek(s => sameThread(s) && s.depth < from.depth || stops().has(s.line)); },
        continue: () => { const wanted = stops(); seek((s, i) => wanted.has(s.line) && !s.note && (s.line !== trace.steps[i - 1].line || s.depth !== trace.steps[i - 1].depth)); }
    };

    function go(i) {
        at = Math.max(0, Math.min(trace.steps.length - 1, i));
        selected = 0;
        show();
    }

    function el(tag, className, text) {
        const node = document.createElement(tag);
        if (className) node.className = className;
        if (text !== undefined) node.textContent = text;
        return node;
    }

    function table(vars, before) {
        const old = new Map(before);
        const list = el("dl", "vars");
        for (const [name, value] of vars) {
            const row = el("div", old.has(name) && old.get(name) === value ? "" : "changed");
            row.append(el("dt", "", name), el("dd", "", value));
            row.title = name + " = " + value;
            list.append(row);
        }
        return list;
    }

    const WHY = {
        steps: "The recording stops here: it holds 2,000 steps. Set a breakpoint further on to record from there.",
        size: "The recording stops here: it is full. Set a breakpoint further on to record from there.",
        time: "The recording stops here: it took too long. Set a breakpoint further on to record from there."
    };

    function show() {
        const step = trace.steps[at], last = at === trace.steps.length - 1;
        const frame = step.frames[selected];
        here.set([{
            range: new monaco.Range(frame.line, 1, frame.line, 1),
            options: { isWholeLine: true, className: selected ? "debug-caller" : "debug-line", glyphMarginClassName: selected ? "" : "debug-arrow" }
        }]);
        if (frame.line >= 1 && frame.line <= model.getLineCount()) editor.revealLineInCenterIfOutsideViewport(frame.line);

        $("debug-step").max = trace.steps.length - 1;
        $("debug-step").value = at;
        $("debug-count").textContent = "Step " + (at + 1) + " of " + trace.steps.length;
        for (const button of document.querySelectorAll("#debug [data-move]")) {
            button.disabled = ["first", "back"].includes(button.dataset.move) ? at === 0 : last && trace.stop !== "";
        }
        const notes = ["Line " + step.line + (step.note ? " " + step.note : "")];
        if (step.thread) notes.push("in " + step.thread);
        $("debug-note").textContent = notes.join(" ") + ".";
        $("debug-end").textContent = last ? WHY[trace.stop] || "This is the last step." : "";

        // Compare with the same call in the step before, counted from the outside in.
        const old = step.before[step.before.length - step.frames.length + selected];
        const vars = $("debug-vars");
        vars.replaceChildren();
        // At the first step nothing is known to have changed.
        const oldVars = at === 0 ? frame.vars : old?.fn === frame.fn ? old.vars : [];
        if (frame.vars.length) vars.append(table(frame.vars, oldVars));
        if (step.globals.length) vars.append(el("h3", "", language.globals), table(step.globals, at === 0 ? step.globals : step.globalsBefore));
        if (!vars.childElementCount) vars.append(el("p", "hint", "No variables yet."));

        $("debug-stack").replaceChildren(...step.frames.map((f, i) => {
            const button = el("button", "", f.fn + ", line " + f.line);
            button.type = "button";
            button.setAttribute("aria-pressed", i === selected);
            button.onclick = () => { selected = i; show(); $("debug-stack").children[i].focus(); };
            return button;
        }));
        if (step.depth > step.frames.length) $("debug-stack").append(el("p", "hint", step.depth - step.frames.length + " more"));
        // Offsets count bytes. At the last step of a complete recording, show also what came after it.
        onOutput(new TextDecoder().decode(last && !trace.stop ? output : output.slice(0, step.out)));
    }

    function stop() {
        if (!trace) return;
        trace = null;
        here.clear();
        $("debug").hidden = true;
        document.body.classList.remove("debugging");
        onEnd();
    }

    /** Records the program and opens the panel. Hands the server's answer to showResult when there is nothing to step through. */
    async function start(showResult) {
        stop();
        const startedWith = lines();
        const version = model.getVersionId();
        const data = await request({ breakpoints: startedWith });
        if (!data) return;
        if (typeof data.trace !== "string") return showResult(data);
        const recorded = parse(data.trace);
        if (!recorded.steps.length) {
            showResult(data);
            toast(startedWith.length ? "The program never reached a breakpoint." : "There was nothing to record.");
            return;
        }
        if (version !== model.getVersionId()) return showResult(data); // edited meanwhile: the lines no longer fit
        trace = recorded;
        output = new TextEncoder().encode(data.output || "");
        ended = data;
        $("debug").hidden = false;
        document.body.classList.add("debugging");
        go(0);
        $("debug").querySelector("[data-move=over]").focus();
    }

    for (const button of document.querySelectorAll("#debug [data-move]")) button.onclick = () => moves[button.dataset.move]();
    $("debug-stop").onclick = () => { stop(); editor.focus(); };
    $("debug-step").oninput = () => go(Number($("debug-step").value));
    model.onDidChangeContent(stop);

    // The keys of VS Code, while there is a recording. Shift goes back.
    addEventListener("keydown", e => {
        // One F5 too many, just after the program ended, must not reload the page.
        if (!trace && e.key === "F5" && !e.ctrlKey && !e.shiftKey && (e.repeat || performance.now() - finishedAt < 1500)) e.preventDefault();
        if (!trace || e.ctrlKey || e.metaKey || e.altKey) return;
        const move = { F5: e.shiftKey ? "stop" : "continue", F10: e.shiftKey ? "back" : "over", F11: e.shiftKey ? "out" : "into" }[e.key];
        if (!move) return;
        e.preventDefault();
        e.stopPropagation();
        if (move === "stop") $("debug-stop").click();
        else if (!document.querySelector("#debug [data-move=" + move + "]").disabled) moves[move]();
    }, true);

    return { start, stop, get active() { return trace !== null; }, get result() { return ended; }, get breakpoints() { return lines(); }, clear: () => setBreakpoints([]) };
};
