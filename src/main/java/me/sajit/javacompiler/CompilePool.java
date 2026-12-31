package me.sajit.javacompiler;

import me.sajit.javacompiler.worker.CompileWorker;
import me.sajit.javacompiler.worker.CompileWorker.Result;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.*;

/** Warm javac processes. One that hangs or dies is replaced, so bad source costs its sender an error and nobody else much. */
final class CompilePool implements AutoCloseable {
    private static final int COMPILE_SECONDS = 10;
    private static final int START_SECONDS = 60;
    private static final int WAIT_SECONDS = 8;

    private final ExecutorService executor;
    private final BlockingQueue<Worker> idle = new LinkedBlockingQueue<>();
    private final List<Worker> all = new CopyOnWriteArrayList<>();
    private final Path classDir;
    private volatile boolean closed;

    /** @param users one worker per entry; a null entry means a plain child process (local development) */
    CompilePool(ExecutorService executor, List<SandboxUser> users) throws IOException {
        this.executor = executor;
        // The application jar nests its classes, where a plain java command cannot load them from.
        classDir = Files.createTempDirectory("compile-worker-");
        String packagePath = CompileWorker.class.getPackageName().replace('.', '/');
        Path target = Files.createDirectories(classDir.resolve(packagePath));
        for (Resource resource : new PathMatchingResourcePatternResolver().getResources("classpath:" + packagePath + "/*.class")) {
            try (InputStream in = resource.getInputStream()) {
                Files.copy(in, target.resolve(resource.getFilename()));
            }
        }
        if (users.getFirst() != null) {
            Files.setPosixFilePermissions(classDir, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        for (SandboxUser user : users) {
            Worker worker = new Worker(user);
            all.add(worker);
            worker.kill();
            prepare(worker);
        }
    }

    /** Where the classes of the worker package are, for others that run them: every sandbox user may read it. */
    Path classDir() {
        return classDir;
    }

    /** @throws TimeoutException if every worker stays busy; hostile or oversized code gives a failed result instead */
    Result submit(int op, String className, String code) throws InterruptedException, TimeoutException {
        Worker worker = idle.poll(WAIT_SECONDS, TimeUnit.SECONDS);
        if (worker == null) {
            throw new TimeoutException();
        }
        Result result = null;
        try {
            result = worker.exchange(op, className, code, COMPILE_SECONDS);
            return result;
        } catch (IOException e) {
            return new Result(true, false, List.of(), className, java.util.Map.of());
        } finally {
            if (result != null) {
                idle.add(worker);
            } else {
                worker.kill();
                prepare(worker);
            }
        }
    }

    /** Starts the worker and has it compile something, so that the first visitor does not wait for a cold javac. */
    private void prepare(Worker worker) {
        if (closed) {
            return;
        }
        executor.execute(() -> {
            try {
                worker.exchange(CompileWorker.COMPILE, "Main", "class Main { public static void main(String[] a) { "
                        + "java.util.List.of(1).stream().map(x -> \"\" + x).forEach(System.out::println); } }", START_SECONDS);
            } catch (Throwable e) {
                worker.kill(); // The next request starts it again.
            } finally {
                idle.add(worker);
            }
        });
    }

    @Override
    public void close() {
        closed = true;
        all.forEach(Worker::kill);
        CompilerService.deleteDirectory(classDir);
    }

    private final class Worker {
        private final SandboxUser user;
        private Process process;
        private DataInputStream in;
        private DataOutputStream out;

        Worker(SandboxUser user) {
            this.user = user;
        }

        Result exchange(int op, String className, String code, int seconds) throws IOException, InterruptedException {
            ensureStarted();
            // Bound to this process: a late answer must never be taken for one of its replacement's.
            DataInputStream in = this.in;
            DataOutputStream out = this.out;
            Future<Result> answer = executor.submit(() -> {
                CompileWorker.writeRequest(out, op, className, code);
                return CompileWorker.readResult(in);
            });
            try {
                return answer.get(seconds, TimeUnit.SECONDS);
            } catch (TimeoutException | ExecutionException e) {
                answer.cancel(true);
                throw new IOException("Compiler gave no answer", e);
            }
        }

        private synchronized void ensureStarted() throws IOException {
            if (process != null && process.isAlive()) {
                return;
            }
            List<String> command = List.of("java", "-Xmx192m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:-UsePerfData",
                    "-XX:+ExitOnOutOfMemoryError", "-cp", classDir.toString(), CompileWorker.class.getName());
            ProcessBuilder builder = new ProcessBuilder(user == null ? command : user.wrap(Path.of("/"), command));
            CompilerService.keepSafeEnvironment(builder);
            process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
            in = new DataInputStream(new BufferedInputStream(process.getInputStream()));
            out = new DataOutputStream(new BufferedOutputStream(process.getOutputStream()));
        }

        synchronized void kill() {
            if (user != null) {
                user.killAllOrStop();
            } else if (process != null) {
                process.destroyForcibly();
            }
            process = null;
        }
    }
}
