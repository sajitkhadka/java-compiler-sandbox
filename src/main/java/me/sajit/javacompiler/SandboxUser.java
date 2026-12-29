package me.sajit.javacompiler;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * A Linux user that one untrusted process tree runs as. Separate users keep programs away from the server, the compilers
 * and each other, and make clean-up exact: whatever still belongs to the user when a run ends is killed or deleted,
 * however it was detached. The server must be root with CAP_SETUID, CAP_SETGID, CAP_CHOWN, CAP_KILL and
 * CAP_DAC_OVERRIDE only; the programs get none of them.
 */
final class SandboxUser {
    private static final int MAX_PROCESSES = 256; // Threads count too.
    private static final long MAX_FILE_BYTES = 16L << 20;
    private static final long MAX_DATA_BYTES = 512L << 20; // Per process; the total is watched through memoryBytes().
    private static final int QUICK_KILL_SECONDS = 2;
    private static final int KILL_SECONDS = 60; // A fork bomb under gVisor has taken over 10.
    private static final int CLEAN_SCANS = 5;
    private static final int CLEAN_SECONDS = 120;
    private static final Path CGROUP = Path.of("/sys/fs/cgroup");

    final int uid;

    SandboxUser(int uid) {
        this.uid = uid;
    }

    /** The command, run as this user with limits it cannot raise, first in line for the OOM killer and last for the CPU. */
    List<String> wrap(Path directory, List<String> command) {
        List<String> wrapped = new ArrayList<>(asUser());
        wrapped.addAll(List.of("prlimit", "--core=0", "--nofile=256", "--nproc=" + MAX_PROCESSES,
                "--fsize=" + MAX_FILE_BYTES, "--data=" + MAX_DATA_BYTES,
                "choom", "-n", "1000", "--", "nice", "-n", "10",
                // Changing directory is left to the user: the server itself may not enter it.
                "env", "--chdir=" + directory));
        wrapped.addAll(command);
        return wrapped;
    }

    private List<String> asUser() {
        return List.of("setpriv", "--reuid=" + uid, "--regid=" + uid, "--clear-groups", "--no-new-privs");
    }

    /**
     * True when the container is about to hit its memory limit, whatever holds the memory: programs can also hide it in
     * empty directories or IPC objects, which belong to no process. False where the kernel does not say (gVisor).
     */
    static boolean containerNearlyFull() {
        try {
            String max = Files.readString(CGROUP.resolve("memory.max")).trim();
            if (max.equals("max")) {
                return false;
            }
            long used = 0;
            for (String line : Files.readAllLines(CGROUP.resolve("memory.stat"))) {
                if (line.startsWith("anon ") || line.startsWith("shmem ") || line.startsWith("slab ")) {
                    used += Long.parseLong(line.substring(line.indexOf(' ') + 1));
                }
            }
            return used > Long.parseLong(max) / 10 * 9;
        } catch (IOException | NumberFormatException e) {
            return false;
        }
    }

    /** Resident memory of everything this user runs. */
    long memoryBytes() throws IOException {
        long total = 0;
        for (ProcessStatus process : processes()) {
            total += process.memoryBytes;
        }
        return total;
    }

    /** Ends the run now, as far as a moment allows. The slot is only handed on after {@link #reset}, which insists. */
    void killAll() {
        killAll(QUICK_KILL_SECONDS, 1);
    }

    /**
     * Returns only when nothing of this user is left alive. If that cannot be achieved the whole server stops: the
     * container is then replaced, which is better than handing a user with a survivor to the next visitor.
     */
    void killAllOrStop() {
        if (!killAll(KILL_SECONDS, CLEAN_SCANS)) {
            stopServer("could not kill the processes of user " + uid);
        }
    }

    /** One look at /proc can miss a process forked while it was being read, so {@code cleanScans} looks in a row must be clean. */
    private boolean killAll(int seconds, int cleanScans) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        int clean = 0;
        for (int round = 0; System.nanoTime() < deadline; round++) {
            try {
                List<ProcessStatus> alive = processes();
                clean = alive.isEmpty() ? clean + 1 : 0;
                if (clean >= cleanScans) {
                    return true;
                }
                alive.forEach(process -> ProcessHandle.of(process.pid).ifPresent(ProcessHandle::destroyForcibly));
                if (round >= 5 && !alive.isEmpty()) {
                    // A fork bomb can outrun a list of pids. kill(-1) hits all at once, but the user can also shoot at this shell.
                    asUser("sh", "-c", "kill -9 -1").waitFor(1, TimeUnit.SECONDS);
                }
            } catch (IOException | DirectoryIteratorException e) {
                clean = 0; // Possibly no process to spare for the helper just now.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
        }
        return false;
    }

    /** Makes {@code directory}, a mount, private to this user. Follow with {@link #reset}: an earlier container may have left things. */
    void claim(Path directory) throws IOException {
        if ((int) Files.getAttribute(directory, "unix:uid") != uid) {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
            Files.setAttribute(directory, "unix:gid", uid);
            Files.setAttribute(directory, "unix:uid", uid);
        }
    }

    /**
     * Kills everything, empties the directory and removes IPC objects. Keeps trying rather than stopping the server: the
     * directory and the IPC objects outlive the container, so a restart would only meet them again.
     */
    void reset(Path directory) throws InterruptedException {
        killAllOrStop();
        for (int attempt = 1; ; attempt++) {
            try {
                // By the server, as the program may have locked itself out. find neither follows links nor minds depth.
                run(new ProcessBuilder("find", directory.toString(), "-mindepth", "1", "-delete"));
                // These two by the user, who is the only one allowed to.
                run(asUserBuilder("find", "/dev/mqueue", "-mindepth", "1", "-user", String.valueOf(uid), "-delete"));
                run(asUserBuilder("ipcrm", "--all"));
                try (DirectoryStream<Path> left = Files.newDirectoryStream(directory)) {
                    if (!left.iterator().hasNext() && !ownsIpcObjects()) {
                        return;
                    }
                }
            } catch (IOException | DirectoryIteratorException e) {
                System.err.println("Cleaning up after user " + uid + ": " + e);
            }
            System.err.println("Clean-up of " + directory + " is not finished after attempt " + attempt);
            Thread.sleep(1000);
        }
    }

    private static void run(ProcessBuilder builder) throws IOException, InterruptedException {
        Process process = quiet(builder);
        if (!process.waitFor(CLEAN_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly();
        }
    }

    private boolean ownsIpcObjects() throws IOException {
        for (String kind : new String[]{"shm", "sem", "msg"}) {
            Path table = Path.of("/proc/sysvipc", kind);
            if (!Files.exists(table)) {
                continue;
            }
            List<String> lines = Files.readAllLines(table);
            List<String> columns = List.of(lines.getFirst().trim().split("\\s+"));
            for (String line : lines.subList(1, lines.size())) {
                if (line.trim().split("\\s+")[columns.indexOf("cuid")].equals(String.valueOf(uid))) {
                    return true;
                }
            }
        }
        return false;
    }

    private Process asUser(String... command) throws IOException {
        return quiet(asUserBuilder(command));
    }

    private ProcessBuilder asUserBuilder(String... command) {
        List<String> full = new ArrayList<>(asUser());
        full.addAll(List.of(command));
        return new ProcessBuilder(full);
    }

    private static Process quiet(ProcessBuilder builder) throws IOException {
        return builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    static void stopServer(String reason) {
        System.err.println("Stopping: " + reason);
        Runtime.getRuntime().halt(1);
    }

    private record ProcessStatus(long pid, long memoryBytes) {}

    /** From /proc/PID/status, not the owner of /proc/PID: a process can make the latter root by turning off core dumps. */
    private List<ProcessStatus> processes() throws IOException {
        List<ProcessStatus> found = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(Path.of("/proc"), "[0-9]*")) {
            for (Path entry : entries) {
                List<String> lines;
                try {
                    lines = Files.readAllLines(entry.resolve("status"), java.nio.charset.StandardCharsets.ISO_8859_1);
                } catch (IOException e) {
                    continue; // It has just ended.
                }
                boolean mine = false;
                boolean zombie = false;
                long threads = 0;
                long resident = 0;
                long anonymous = -1;
                for (String line : lines) {
                    if (line.startsWith("Uid:")) {
                        mine = number(line) == uid;
                    } else if (line.startsWith("State:")) {
                        zombie = line.contains("Z") || line.contains("X");
                    } else if (line.startsWith("Threads:")) {
                        threads = number(line);
                    } else if (line.startsWith("VmRSS:")) {
                        resident = number(line);
                    } else if (line.startsWith("RssAnon:") || line.startsWith("RssShmem:")) {
                        anonymous = Math.max(anonymous, 0) + number(line);
                    }
                }
                // A zombie is dead, unless only its first thread has ended.
                if (mine && (!zombie || threads > 1)) {
                    found.add(new ProcessStatus(Long.parseLong(entry.getFileName().toString()),
                            (anonymous >= 0 ? anonymous : resident) * 1024));
                }
            }
        }
        return found;
    }

    private static long number(String line) {
        return Long.parseLong(line.substring(line.indexOf(':') + 1).trim().split("\\s+")[0]);
    }
}
