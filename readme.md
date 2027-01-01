# JVMPad - Free Online Java Compiler, Debugger & REST API

Compile and run Java code from your browser or from any language with a single HTTP request.
Free, no sign-up, no API key. Built with Spring Boot 3 and Java 21.

🌐 **Live app**: [jvmpad.com](https://jvmpad.com)
📖 **API docs**: [jvmpad.com/docs](https://jvmpad.com/docs)

![JVMPad running a Java program](docs/screenshot.png)

## 🚀 Features

-   Full-page Java editor built on Monaco, the editor inside VS Code: bracket matching and auto-closing, multi-cursor, find, folding, the F1 command palette, optional Vim keys
-   Errors and warnings from `javac` while you type (squiggles, hover, F8), with a quick fix for missing imports; stack traces link back to the code
-   A debugger: breakpoints, step over, into, out and backwards, with variables, call stack and output at every step
-   Completion for keywords, common JDK classes (adds the import) and snippets (`psvm`, `sout`, `fori`)
-   Share links that carry the program in the URL itself, so nothing is stored on the server
-   Runnable examples, open/download `.java` files, and drafts kept in the browser
-   Free REST API: `POST /api/compile` compiles and runs a snippet
-   Standard-input support, line by line (`stdin`) or as whitespace-separated values (`input`)
-   Line-accurate compiler errors
-   Per-IP rate limiting with Bucket4j
-   Container-ready with Jib

## 🆓 Using the Free API

No authentication or API key is required.

**Base URL**: `https://jvmpad.com` (the earlier `java-sandbox.sajitkhadka.com` still answers API calls; its pages redirect)
**Endpoint**: `POST /api/compile`
**Content-Type**: `application/json`

### Request

| Field   | Type   | Required | Description                                                                 |
| ------- | ------ | -------- | --------------------------------------------------------------------------- |
| `code`  | string | yes      | Full Java source containing a class with `public static void main`.        |
| `input` | string | no       | Whitespace-separated values sent to stdin, one per line (max 100 values).  |
| `stdin` | string | no       | Raw standard input, passed through unchanged (max 64 KB). Use it for `nextLine()` or loops. Overrides `input`. |

### Response

Successful run:

```json
{
    "status": "success",
    "message": "Hello, World!",
    "phase": "run",
    "stdout": "Hello, World!\n",
    "stderr": "",
    "exitCode": 0,
    "timedOut": false,
    "durationMs": 84
}
```

`message` is stdout followed by stderr, trimmed. The fields from `phase` down are present whenever the program was started,
including runs that fail or time out (`exitCode` is `null` after a timeout, and `stdout` holds what was printed before it).

Compilation failure (a runtime failure has the same `errors` list, with `line` 0, plus the run fields above):

```json
{
    "status": "error",
    "phase": "compile",
    "errors": [{ "line": 3, "column": 14, "message": "';' expected" }]
}
```

Compile errors, runtime errors and timeouts are returned with HTTP `200` and `"status": "error"`; check the `status` field.
Malformed requests use real HTTP codes with the same body shape:

| HTTP | When                                                          |
| ---- | ------------------------------------------------------------- |
| 400  | `code` is missing/blank, or contains no class declaration     |
| 413  | `code` or `stdin` is longer than 64 KB (65,536 characters)    |
| 429  | rate limit exceeded (see below)                               |
| 503  | the server is already running its maximum parallel programs; retry after the `Retry-After` seconds |

### Debugging

`POST /api/debug` with `{"code": "...", "stdin": "...", "breakpoints": [12]}` runs the program once and adds a recording of
every line it ran, with the call stack and the variables: [`docs/debug-trace.md`](docs/debug-trace.md). It counts as a run.

The server records up to 2,000 steps, 2 MB or 6 seconds; the program then finishes without a recording. With breakpoints the
recording starts at the first one reached, so set one to look at something late in a long run. On the page, click a line
number, or anywhere else left of the code (or press F9), for a breakpoint. After the last one, Continue ends the program. F5, F10 and F11 work as in VS Code, and Shift+F10 steps back.

### Checking without running

`POST /api/check` with `{"code": "..."}` compiles only and returns every error and warning. It has its own limit of
60 requests per 30 seconds per IP. The editor uses it for the squiggles.

```json
{
    "problems": [{ "severity": "error", "line": 2, "column": 13, "endColumn": 19, "message": "incompatible types: ..." }]
}
```

`endColumn` is absent when the problem has no single-line range.

### Examples

**curl**

```bash
curl -X POST https://jvmpad.com/api/compile \
  -H "Content-Type: application/json" \
  -d '{"code": "public class Main { public static void main(String[] args) { System.out.println(\"Hello, World!\"); } }"}'
```

**With input**

```bash
curl -X POST https://jvmpad.com/api/compile \
  -H "Content-Type: application/json" \
  -d '{"code": "import java.util.Scanner; public class Main { public static void main(String[] a) { Scanner s = new Scanner(System.in); System.out.println(s.nextInt() + s.nextInt()); } }", "input": "2 3"}'
```

**JavaScript**

```js
const res = await fetch("https://jvmpad.com/api/compile", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ code: "public class Main { public static void main(String[] a){ System.out.println(1+1); } }" }),
});
console.log(await res.json());
```

**Python**

```python
import requests

r = requests.post(
    "https://jvmpad.com/api/compile",
    json={"code": "public class Main { public static void main(String[] a){ System.out.println(1+1); } }"},
)
print(r.json())
```

### ⏱️ Rate limits and quotas

| Limit               | Value                                         |
| ------------------- | --------------------------------------------- |
| Request rate        | **30 requests per 30 seconds per client IP**  |
| Execution timeout   | 5 seconds per run, 12 when debugging          |
| Input values        | at most 100 per request                       |
| Code size           | 64 KB                                         |
| Output size         | first 64 KB of output is returned, the rest is truncated |
| Program memory      | 128 MB heap                                   |
| Parallel runs       | 4 programs at once, server-wide; 2 of them debugging |
| Cost                | Free                                          |

When you exceed the request rate the API returns `HTTP 429 Too Many Requests`:

```json
{ "error": "Too many requests. Please try again later." }
```

Every response carries `X-RateLimit-Limit` and `X-RateLimit-Remaining`; a `429` also carries `Retry-After` (seconds).
Tokens refill continuously, so wait that long and retry. For batch workloads, space requests out
(about one per second sustained) or run your own copy using the instructions below.
The service is provided as-is with no uptime guarantee; don't rely on it for production traffic.

> Note: CORS is restricted to `jvmpad.com`, `sajitkhadka.com` origins and `localhost:3000`. Calls from other websites' browser
> code will be blocked; call the API from a server, script or CLI instead.

## 🛠️ Building and Running Locally

Requires JDK 21 (a full JDK, not a JRE, since the app uses the system Java compiler).

```bash
git clone https://github.com/sajitkhadka/java-compiler-sandbox.git
cd java-compiler-sandbox
./mvnw spring-boot:run
```

The app is then available at `http://localhost:8080` (UI at `/`, docs at `/docs`).

Build a jar with `./mvnw clean package`.

## 🐳 Docker

```bash
# Build the image with Jib
./mvnw compile jib:dockerBuild

# Run it
docker run -p 8080:8080 online-java-compiler:latest
```

> ⚠️ Started like this, submitted programs run as the server's own user. That is fine on your own machine, but do not put it
> on the internet. For that, run the `web` and `runner` profiles as two containers:
> [how isolation works](docs/adr/0001-run-submitted-code-in-a-separate-runner.md), with a working `docker run` setup in
> [`scripts/isolation_test.py`](scripts/isolation_test.py), which also attacks it.

## 🤝 Contributions

Contributions, issues and feature requests are welcome - open a pull request or an
[issue](https://github.com/sajitkhadka/java-compiler-sandbox/issues).

## 📄 License

[MIT](LICENSE). Java is a trademark of Oracle; JVMPad is not affiliated with Oracle.
