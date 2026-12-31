# The debug trace

`POST /api/debug` takes `{"code", "input", "breakpoints": [3, 17]}` (JVMPad: `stdin` in place of `input`) and answers like
`POST /api/compile`, plus two fields once the program was started:

- `output`: everything the program printed, on either stream, in order and untrimmed.
- `trace`: text, one JSON object per line. It is written by processes that share a user with the program, so **the server
  never reads it and a client must not trust it**: skip what does not parse, and show values as text, never as HTML.

Without breakpoints the recording starts with the program; with them, at the first one it reaches. Then every line is
recorded, so a client finds the later breakpoints itself. A breakpoint on a line without code means the next one that has some.

| Line | Meaning |
| --- | --- |
| `{"lines": [1, 2, 5]}` | lines that have code. Java sends one per class, as it is loaded |
| `{"stop": "steps"}` | the recording ended before the program did: `steps` (2,000), `size` (2 MB) or `time` (6 s). The program ran on |
| anything with `frames` | a step: the moment before a line runs |

Fields of a step:

| Field | Meaning |
| --- | --- |
| `frames` | the call stack, innermost first, at most 25: `{"fn": "fact", "line": 4, "vars": [["n", "3"]]}`. Values are text |
| `keep` | this many outermost frames of the previous step come after `frames`; they are the same, so they are not repeated |
| `depth` | the real number of frames, up to 512 in Go and Java. "Step over" is the next step with a depth no greater than this one's |
| `out` | how many bytes of `output` were printed by then (UTF-8) |
| `globals` | package variables, module variables or static fields. Missing when nothing changed |
| `thread` | missing for the main one. Steps of all threads are in one list, in the order they happened |
| `note` | Python only: `returns 6`, `raises ValueError('x')`, `end of the program` |

The recorders are `internal/runner/trace.py`, `gotrace/` and, in java-compiler-sandbox, `DebugRecorder.java`. The page's side,
`web/static/shared/debug.js`, is the same file in both repos.
