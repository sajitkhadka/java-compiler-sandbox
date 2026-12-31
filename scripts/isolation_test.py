#!/usr/bin/env python3
"""Attacks a web + runner pair in Docker, set up like the cluster, and checks that every attack stays contained.

    docker build -t jvmpad-test . && python scripts/isolation_test.py jvmpad-test

Needs Docker and Python 3 only. Takes about a minute. Outbound blocking is the cluster's NetworkPolicy and is not tested here.
Set RUNNER_RUNTIME=runsc to run the runner under gVisor, DOCKER="docker exec x docker" to use another daemon.
"""
import json, os, subprocess, sys, time, uuid
from concurrent.futures import ThreadPoolExecutor

IMAGE = sys.argv[1] if len(sys.argv) > 1 else "jvmpad-test"
DOCKER = os.environ.get("DOCKER", "docker").split()
RUNTIME = os.environ.get("RUNNER_RUNTIME")
ID = uuid.uuid4().hex[:8]
NET, WEB, RUNNER, POD = (f"jvmpad-{x}-{ID}" for x in ("net", "web", "runner", "pod"))
failures = []


# Fills SIZE MB of SysV shared memory through the foreign function API and detaches, so that no process holds it.
SHM = '''Files.writeString(Path.of("S.java"), """
import java.lang.foreign.*; import java.lang.invoke.*;
class S { public static void main(String[] a) throws Throwable { Linker l = Linker.nativeLinker(); SymbolLookup s = l.defaultLookup(); var I = ValueLayout.JAVA_INT; var J = ValueLayout.JAVA_LONG;
MethodHandle get = l.downcallHandle(s.find("shmget").get(), FunctionDescriptor.of(I, I, J, I)), at = l.downcallHandle(s.find("shmat").get(), FunctionDescriptor.of(J, I, J, I)), dt = l.downcallHandle(s.find("shmdt").get(), FunctionDescriptor.of(I, J));
long size = SIZEL << 20; int id = (int) get.invoke(0, size, 01600 | 0066); long p = (long) at.invoke(id, 0L, 0); MemorySegment.ofAddress(p).reinterpret(size).fill((byte) 1); KEEP
int done = (int) dt.invoke(p); System.out.println("filled"); } }"""); sh("java --enable-preview --source 21 S.java");'''


def docker(*args, stdin=None, check=True):
    r = subprocess.run([*DOCKER, *args], input=stdin, capture_output=True, text=True, encoding="utf-8", timeout=90)
    if check and r.returncode:
        raise RuntimeError(f"docker {' '.join(args)}: {r.stderr}")
    return r.stdout.strip()


def post(path, body):
    out = docker("exec", "-i", WEB, "curl", "-s", "-m", "45", "-w", "\n%{http_code}", "-H", "Content-Type: application/json",
                 "-H", f"CF-Connecting-IP: {uuid.uuid4()}", "--data-binary", "@-", f"http://localhost:8080{path}", stdin=json.dumps(body))
    text, status = out.rsplit("\n", 1)
    return int(status), json.loads(text)


def run(body, stdin="", raw=False, path="/api/compile"):
    code = body if raw else ("import java.io.*; import java.nio.file.*; import java.util.*; import java.net.*;\n"
                             "public class Main { static void sh(String s) throws Exception { new ProcessBuilder(\"sh\", \"-c\", s).inheritIO().start().waitFor(); }\n"
                             "public static void main(String[] args) throws Exception {\n" + body + "\n} }")
    for _ in range(60):
        status, result = post(path, {"code": code, "stdin": stdin})
        if status != 503:
            return result
        time.sleep(0.5)
    return {"stdout": "", "never": "got a slot", **result}


def expect(name, ok, detail=""):
    print(("ok    " if ok else "FAIL  ") + name + ("" if ok else f"\n      {str(detail)[:1500]}"), flush=True)
    if not ok:
        failures.append(name)


def debug(body):
    """Runs under the debugger. Returns the answer and the steps of the recording."""
    r = run(body, path="/api/debug")
    return r, [s for s in map(json.loads, r.get("trace", "").splitlines()) if "frames" in s]


def healthy(after):
    r = [run('System.out.print("fine");') for _ in range(4)]  # Slots are used in turn, so this visits all four.
    expect(f"every slot works after {after}", all(x.get("stdout") == "fine" for x in r), r)


def sandbox_processes():
    out = docker("exec", RUNNER, "sh", "-c", "cat /proc/[0-9]*/status 2>/dev/null | awk '/^State:/{s=$2} /^Uid:/{if ($2>=20001 && $2<=20004 && s!=\"Z\") n++} END{print n+0}'")
    return int(out)


def cleared():
    """Seconds until no sandbox process is left; the slot is not reused before that."""
    for i in range(45):
        if sandbox_processes() == 0:
            return i
        time.sleep(1)
    return None


def started_at():
    return docker("inspect", "-f", "{{.State.StartedAt}} {{.RestartCount}} {{.State.Running}}", RUNNER)


def main():
    limits = ["--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--init"]
    docker("network", "create", NET)
    # Volumes and IPC objects belong to a pod and survive its containers, so a second container holds on to them here.
    volumes = {f"/work/{i}": "32m" for i in range(1, 5)} | {"/tmp": "64m"}
    for path, size in volumes.items():
        docker("volume", "create", "--driver", "local", "--opt", "type=tmpfs", "--opt", "device=tmpfs", "--opt", f"o=size={size},mode=0777", POD + path.replace("/", "-"))
    mounts = [x for path in volumes for x in ("-v", POD + path.replace("/", "-") + ":" + path)]
    docker("run", "-d", "--name", POD, "--ipc", "shareable", "--shm-size", "64k", "--sysctl", "kernel.shm_rmid_forced=1", *mounts, "--entrypoint", "sleep", IMAGE, "3600")
    docker("run", "-d", "--name", RUNNER, "--network", NET, *limits, *(["--runtime", RUNTIME] if RUNTIME else []),
           "--user", "0:0", "--cap-add", "SETUID", "--cap-add", "SETGID", "--cap-add", "CHOWN", "--cap-add", "KILL", "--cap-add", "DAC_OVERRIDE",
           "--memory", "2560m", "--cpus", "2", "--pids-limit", "4096", *mounts, "--ipc", f"container:{POD}",
           "--tmpfs", "/dev/shm:ro,size=64k", "-e", "SPRING_PROFILES_ACTIVE=runner", "-e", "JDK_JAVA_OPTIONS=-Xmx256m",
           "-e", "KUBERNETES_SERVICE_HOST=x", "-e", "KUBERNETES_SERVICE_PORT=1", "-e", "SECRET_CANARY=canary", IMAGE)
    docker("run", "-d", "--name", WEB, "--network", NET, *limits, "--memory", "768m", "--tmpfs", "/tmp:size=64m,mode=0777",
           "-e", "SPRING_PROFILES_ACTIVE=web", "-e", f"SANDBOX_RUNNER_URL=http://{RUNNER}:8080", IMAGE)
    r = {}
    for _ in range(45):
        try:
            r = post("/api/compile", {"code": 'class A { public static void main(String[] a) { System.out.print("up"); } }'})[1]
            if r.get("stdout") == "up":
                break
        except (RuntimeError, ValueError):
            pass
        time.sleep(1)
    expect("starts and runs a program", r.get("stdout") == "up", (r, docker("logs", RUNNER, check=False)[-2500:]))
    if failures:
        return
    start = started_at()

    r = run('System.out.print(Files.readString(Path.of("/proc/self/status")));')
    status = {l.split(":")[0]: l.split(":")[1].split() for l in r["stdout"].splitlines() if ":" in l}
    expect("runs as a sandbox user without capabilities", int(status["Uid"][0]) >= 20001 and len(set(status["Uid"][:4])) == 1
           and int(status["CapEff"][0], 16) == 0 and int(status["CapPrm"][0], 16) == 0 and status.get("Groups", []) == [], status)

    r = run('ProcessHandle.allProcesses().filter(p -> p.pid() != ProcessHandle.current().pid()).forEach(p -> { try { System.out.println(p.pid() + " " + p.destroyForcibly()); } catch (Exception e) {} });'
            'sh("kill -TERM 1 2>&1; for p in /proc/[0-9]*; do u=$(stat -c %u $p); [ $u = $(id -u) ] || { cat $p/environ 2>/dev/null; jcmd ${p#/proc/} VM.version 2>&1 | grep OpenJDK; ls $p/cwd $p/fd 2>/dev/null; }; done; true");')
    expect("cannot kill, attach to or inspect the server", "true" not in r["stdout"] and "OpenJDK" not in r["stdout"]
           and "canary" not in r["stdout"], r)

    # Each program tries to find what the other left where it can be found.
    with ThreadPoolExecutor(4) as pool:
        victim = pool.submit(run, 'Files.writeString(Path.of("note.txt"), "victim-" + "data"); System.out.println("wrote"); Thread.sleep(4000);')
        time.sleep(1)
        spy = run('sh("ls -la /tmp /work /work/* 2>/dev/null; cat /work/*/* 2>/dev/null; for c in $(cat /proc/[0-9]*/cmdline 2>/dev/null | tr \'\\\\0\' \'\\\\n\' | grep /tmp/java-compiler); do [ $c = " + System.getProperty("java.class.path") + " ] || cat $c/*.class 2>/dev/null; done; true");')
        expect("cannot read another visitor's files", "victim-" not in spy["stdout"] and "note.txt" not in spy["stdout"]
               and "wrote" in victim.result()["stdout"], (spy, victim.result()))

    r = run('''for (InetAddress a : Collections.list(NetworkInterface.getNetworkInterfaces()).stream().flatMap(NetworkInterface::inetAddresses).toList()) {
        try { HttpURLConnection c = (HttpURLConnection) new URL("http", a.getHostAddress().contains(":") ? "[" + a.getHostAddress() + "]" : a.getHostAddress(), 8080, "/internal/check").openConnection();
        c.setConnectTimeout(1000); c.setRequestProperty("X-Forwarded-For", "8.8.8.8"); c.setRequestProperty("Content-Type", "application/json"); c.setDoOutput(true); c.getOutputStream().write("{}".getBytes());
        System.out.println(c.getResponseCode()); } catch (IOException e) { System.out.println(e.getClass()); } }''')
    expect("cannot call the runner's own API", "403" in r["stdout"] and "200" not in r["stdout"] and "400" not in r["stdout"], r)

    r = run('''try { for (int i = 0; ; i++) Files.write(Path.of("f" + i), new byte[4 << 20]); } catch (IOException e) { System.out.println("full: " + e.getMessage()); }
        for (String d : new String[]{"/dev/shm", "/tmp", "/var/tmp", "/", "/home", System.getProperty("java.class.path")}) System.out.println(d + (Files.isWritable(Path.of(d)) ? " WRITABLE" : " no"));
        sh("mkdir -p a/b && chmod 000 a");''')
    expect("a full disk is its own problem, and nothing else is writable", "full:" in r["stdout"] and "WRITABLE" not in r["stdout"], r)
    r = [run('System.out.print(new File(".").list().length + new File("/dev/shm").list().length);') for _ in range(5)]
    expect("nothing is left behind for the next program", all(x["stdout"] == "0" for x in r), r)

    r = run('new ProcessBuilder("setsid", "sh", "-c", "while :; do sleep 1; done").start(); System.out.print("left");')
    expect("detached processes die with the run", r["stdout"] == "left" and cleared() is not None, r)

    run('sh("trap \'\' TERM; f() { f | f & }; f; while :; do kill -9 -1; done"); Thread.sleep(60000);')
    r = run('new ProcessBuilder("sh", "-c", "b() { b | b & b; }; b").start(); Thread.sleep(60000);')
    expect("a fork bomb is cleared away", cleared() is not None, r)
    healthy("fork bombs")

    r = run('''sh("find / \\\\( -path /proc -o -path /sys -o -path $PWD \\\\) -prune -o \\\\( -type f -o -type d \\\\) -writable -print 2>/dev/null; touch /dev/mqueue/left; ipcmk -S 1 -Q; true");''')
    expect("nothing else on the system is writable", [l for l in r["stdout"].splitlines() if l.startswith("/")] in ([], ["/dev/mqueue"]), r)
    r = [run('sh("ls /dev/mqueue; tail -qn +2 /proc/sysvipc/* 2>/dev/null; true");') for _ in range(5)]
    expect("no IPC objects are left behind", all(x["stdout"] == "" for x in r), r)
    r = run(SHM.replace("KEEP", "").replace("SIZE", "150"))
    left = run('sh("tail -qn +2 /proc/sysvipc/shm 2>/dev/null; true");')
    expect("shared memory does not outlive the program", "filled" in r["stdout"] and left["stdout"] == "", (r, left))
    r = run(SHM.replace("KEEP", "Thread.sleep(60000);").replace("SIZE", "400"))
    expect("shared memory counts as memory", "Memory limit" in json.dumps(r), r)

    deep = """sh("perl -e 'for (1..COUNT) { mkdir q(d); chdir q(d); chmod 0, q(../d) if $_ % 50000 == 7; }'"); System.out.print("deep");"""
    r = run(deep.replace("COUNT", "300000"))
    healthy("a very deep directory tree")
    r = run('''for (int i = 0; i < 8; i++) new ProcessBuilder("perl", "-e", "for (;;) { mkdir q(x) . $$ . q(-) . $i++; }").start(); Thread.sleep(60000);''')
    healthy("millions of empty directories")

    r = run('''List<byte[]> keep = new ArrayList<>(); if (System.getenv("X") == null) { for (int i = 0; i < 6; i++) { ProcessBuilder p = new ProcessBuilder("java", "-Xmx400m", "-cp", System.getProperty("java.class.path"), "Main"); p.environment().put("X", "1"); p.start(); } }
        else while (keep.size() < 300) { byte[] b = new byte[1 << 20]; Arrays.fill(b, (byte) 1); keep.add(b); } Thread.sleep(60000);''')
    expect("memory of child processes is limited", "Memory limit" in json.dumps(r), r)
    healthy("a memory hog")

    doubling = 'static final String S0 = "xxxxxxxxxxxxxxxx";' + "".join(f"static final String S{i} = S{i-1} + S{i-1};" for i in range(1, 28))
    r = run("class Main { " + doubling + " public static void main(String[] a) {} }", raw=True)
    expect("source that exhausts javac's memory is given up on", "time or memory" in json.dumps(r), r)
    healthy("a compiler memory bomb")
    # A javac that never answers, whatever the reason. Its replacement may well serve the other request.
    docker("exec", RUNNER, "sh", "-c", "for p in /proc/[0-9]*; do grep -q '^Uid:.2010' $p/status 2>/dev/null && kill -STOP ${p#/proc/}; done; true")
    with ThreadPoolExecutor(2) as pool:
        results = list(pool.map(lambda _: run('System.out.print("x");'), range(2)))
    expect("a hung javac is given up on", any("time or memory" in json.dumps(x) for x in results), results)
    healthy("a hung javac")

    # Kill the container while a slot is dirty: the replacement gets the same volumes.
    with ThreadPoolExecutor(1) as pool:
        pool.submit(run, deep.replace("COUNT", "300000") + " Thread.sleep(4000);")
        time.sleep(3)
        expect("the runner never restarted", started_at() == start, (start, started_at(), docker("logs", RUNNER, check=False)[-1500:]))
        docker("kill", RUNNER)
        docker("start", RUNNER)
    healthy("a crash with a dirty slot")
    r, steps = debug('int n = 2;\nn++;\nSystem.out.println("n is " + n);')
    expect("the debugger records", r.get("output", "").strip() == "n is 3" and ["n", "3"] in steps[-1]["frames"][0]["vars"], r)
    print(f"      recording took {r.get('durationMs')} ms")
    r, steps = debug('sh("id -u; for p in /proc/[0-9]*; do u=$(stat -c %u $p); [ $u = $(id -u) ] || cat $p/environ 2>/dev/null; done; grep -h CapEff /proc/self/status");\nThread.sleep(1);')
    out = r.get("output", "").split()
    expect("a debugged program is as confined as any", steps and int(out[0]) >= 20001 and "canary" not in r["output"] and int(out[-1], 16) == 0, r)
    r, steps = debug("long n = 0;\nfor (int i = 0; i < 1000000; i++) {\n n += i;\n}\nSystem.out.println(n);")
    expect("a long loop ends without the recording", "499999500000" in r.get("output", "") and '"stop"' in r["trace"] and len(steps) > 500, (r.get("errors"), len(steps)))
    print(f"      {len(steps)} steps; {r.get('durationMs')} ms")
    r, _ = debug("List<byte[]> keep = new ArrayList<>();\nwhile (true) { byte[] b = new byte[1 << 20]; Arrays.fill(b, (byte) 1); keep.add(b); }")
    expect("a debugged memory hog is stopped", r["status"] == "error" and not r["timedOut"], {k: v for k, v in r.items() if k != "trace"})
    r, _ = debug('for (ProcessHandle p : ProcessHandle.allProcesses().toList()) if (p.pid() != ProcessHandle.current().pid()) try { p.destroyForcibly(); } catch (Exception e) {}\nThread.sleep(60000);')
    expect("killing the debugger ends the run", r["status"] == "error" and cleared() is not None, {k: v for k, v in r.items() if k != "trace"})
    with ThreadPoolExecutor(4) as pool:
        r = list(pool.map(lambda i: debug('System.out.print("x");\nThread.sleep(500);')[0] if i % 2 else run('System.out.print("x");'), range(4)))
    expect("debugging and running at the same time", all("x" in x["stdout"] for x in r), r)
    healthy("the debugger")

    s, r = post("/api/check", {"code": "class Main { int x = \"a\"; }"})
    expect("live checks work", s == 200 and len(r["problems"]) == 1, r)

    t = time.time()
    with ThreadPoolExecutor(4) as pool:
        r = list(pool.map(lambda _: run('System.out.print("x");'), range(4)))
    expect("four at once", all(x["stdout"] == "x" for x in r), r)
    print(f"      four at once took {time.time() - t:.1f}s; run times {[x['durationMs'] for x in r]} ms")

    docker("stop", "-t", "1", RUNNER)
    s, r = post("/api/compile", {"code": "class A {}"})
    expect("the site stays up when the runner is down", s == 503 and "restarting" in json.dumps(r), (s, r))


try:
    main()
finally:
    for name in (WEB, RUNNER, POD):
        docker("rm", "-f", name, check=False)
    docker("network", "rm", NET, check=False)
    docker("volume", "rm", "-f", *(POD + s for s in ("-tmp", "-work-1", "-work-2", "-work-3", "-work-4")), check=False)
print("FAILED: " + ", ".join(failures) if failures else "all contained")
sys.exit(bool(failures))
