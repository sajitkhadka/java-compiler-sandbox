# 1. Run submitted code in a separate runner, as throwaway users

Date: 2026-12-28. Status: accepted.

## Context

Submitted programs used to run in the web server's container as the web server's user. The pod kept them away from the
network and the host, but not from the site: a program could attach to the server's JVM, stop it, read other visitors'
files, leave processes behind, or fill the disk until the pod was evicted. javac ran inside the server without a time
limit, so source that keeps it busy blocked a run slot for good.

## Decision

One image, three roles, chosen by Spring profile:

- `web`: the site and the rate limit. Never compiles or runs code; it calls the runner and refuses to start without one.
- `runner`: compiles and runs. Assumed hostile. Its NetworkPolicy lets only the web pod in and nothing out.
- none: both in one process without isolation, for local development only.

Inside the runner (`SandboxUser`):

- Each of the 4 run slots has its own Linux user and its own small in-memory directory. After a run, everything the user
  still owns is killed or deleted, IPC objects included. A slot is not reused until it is clean. If processes survive, the
  runner exits and Kubernetes replaces it.
- Processes, open files, file size and memory per process are limits set by the kernel. Memory of the whole run is
  measured every 100 ms and ends the run above 320 MB. All runs end when the container is at 90% of its memory, because
  empty directories and IPC objects use memory that belongs to no process.
- javac runs in two long-lived worker processes under users of their own, and is killed after 10 seconds.
- The runner refuses calls from its own addresses, or a program could submit its own successor for ever.
- The server part is root with SETUID, SETGID, CHOWN, KILL and DAC_OVERRIDE only. Programs get no capabilities.

## Alternatives

- **A pod per run**: the cleanest boundary, but seconds of start-up on this node, and the site would need rights to create pods.
- **Namespaces per run (bubblewrap, nsjail)**: need privileges the pod should not have.
- **gVisor alone**: protects the host's kernel but not the site or other visitors. It could be an extra layer for the runner pod
  (`k8s-config/java-sandbox/host-setup.sh` installs it), not a replacement.

## Consequences

- A kernel bug is still the way from a program to the host, so host kernel updates (and their reboots) matter.
- A program that allocates very fast across several processes can beat the 100 ms check and get the runner OOM-killed.
  The site stays up and answers 503 until the runner is back.
- gVisor is prepared but off. In tests nothing escaped it, but after a fork bomb it slowed the whole pod for a while, so other
  visitors' runs timed out or could not start threads. With the normal runtime they are not affected.
- `scripts/isolation_test.py` attacks a real pair of containers. Run it after touching any of this.
