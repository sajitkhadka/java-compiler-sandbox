# 2. The debugger replays a recording

Date: 2026-12-31. Status: accepted.

## Context and decision

`POST /api/debug` runs the program once and records every line; the page then steps through the recording, backwards too.
Why not a live debugger: ADR 0004 in go-sandbox, which shares the trace format (`docs/debug-trace.md`) and `debug.js`.
What is particular to Java:

- `DebugRecorder` is a second JVM that starts the program and watches it through JDI. It runs in the program's slot, as the
  program's user, so everything of ADR 0001 holds for it. The web pod still only relays.
- The recorder listens on a loopback port and the program connects to it, once. The other way around, the program would
  open a port through which any other program in the pod could run code in it.
- Local variables need `-g`, so there is a third compiler operation, used for debugging only.
- Values are read from fields, never with `toString()`. `ValueWriter` therefore knows the inside of the common collections;
  a new JDK can change that, and `DebugApiTest` would notice.

## Consequences

- Two recordings at a time with 448 MB each, in place of 320 MB for a run; the memory limit of the runner pod stays as it is.
- Another program that finds the port in the moment before the right one connects can feed the recorder a false trace. It
  gains nothing else: no code of the visitor or the server runs on its behalf.
- A debugged program starts about half a second later. Recording stops after 2,000 steps, 2 MB or 6 seconds.
