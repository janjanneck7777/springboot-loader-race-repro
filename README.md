# springboot-loader-race-repro

Minimal, standalone reproduction of a Spring Boot 4 nested-jar loader race
([spring-boot#43290](https://github.com/spring-projects/spring-boot/issues/43290))
that surfaces as `NoClassDefFoundError` / `ZipFile closed` at startup when the
Elastic APM Java agent is attached.

It depends only on public Maven Central artifacts (Spring Boot 4.0.6,
`mongodb-driver-sync` 5.8.0, `elastic-apm-agent` 1.56.0) and needs no running
MongoDB server, so it can be built and shared as-is (e.g. attached to an
upstream issue).

## What this reproduces

Creating a `MongoClient` against a multi-host replica-set connection string
spins up one cluster-monitor thread per host. Each thread tries to load
`mongodb-driver-core` classes (e.g. `InternalStreamConnection`) for the first
time at (almost) the same instant, **before any socket connect is attempted**.
When the fat jar is loaded through Spring Boot 4's new nested-jar loader, that
concurrent first-load can race: while one thread is reading a class from the
nested jar, the jar is closed/released underneath it, producing:

```
NoClassDefFoundError: com/mongodb/internal/connection/InternalStreamConnection
Caused by: ClassNotFoundException ... Caused by: IOException/ZipException: Stream closed / ZipFile closed
```

This tool isolates that mechanism from everything else: no Spring context, no
cloud access, and **no reachable MongoDB server** is required — the dummy hosts
use the reserved `192.0.2.0/24` range (RFC 5737), so connection attempts fail
fast, long after the class-loading race window has already passed (or not).

## The Elastic APM agent is the trigger

The latent Spring Boot 4 loader race exists with or without APM, but in
practice it is **very hard to hit without an agent installed**: repeated local
runs keep the nested jar warm in the OS page cache, collapsing the race window
to near-zero. In this repro, hundreds of agent-free iterations produced **zero**
failures.

This repro attaches the Elastic APM Java agent at runtime from within `main()`
via `ElasticApmAttacher.attach()` **before** the Mongo client and its
cluster-monitor threads start (`elastic-apm-agent` 1.56.0), because that is what
makes the race actually fire. Set `APM_OFF=true` (env) or `-Dapm.off=true` to
skip attachment and confirm the difference.

### What the agent actually does (from the captured diagnostics)

The forensic report (see below) pins the mechanism down precisely. It is **not**
just generic GC/allocation pressure — it is a *second, concurrent open of the
application fat jar by the agent*:

1. The Elastic APM agent instruments via **`invokedynamic`**. The first time an
   instrumented call site links **on an application thread**, the agent runs
   `co.elastic.apm.agent.bci.IndyBootstrap` → `PackageScanner`.
2. `PackageScanner` calls **`java.nio.file.FileSystems.newFileSystem(...)`**,
   which opens the application jar **again** as a `jdk.nio.zipfs.ZipFileSystem`
   (a full central-directory scan) — completely separate from Spring Boot's own
   nested-jar loader.
3. This links lazily via the driver's **first `logger.error(...)` call** on a
   `cluster-*` monitor thread — i.e. exactly when several monitor threads are
   first-loading the same `mongodb-driver-core` classes and are all blocked on
   the same class-init monitor. Maximum concurrent access to the one jar file.

So two independent readers hit the same fat jar at the same instant: Spring
Boot's `NestedJarFile`/`ZipContent`/`ZipInflaterInputStream` path, and the
agent's zipfs `ZipFileSystem`. The result is
`NestedJarFile$JarEntryInputStream.ensureOpen` → `ZipException: ZipFile closed`
→ `NoClassDefFoundError: .../InternalStreamConnection`, on `cluster-*` threads —
which does **not** occur with the agent detached.

This implicates the interaction between Spring Boot's custom nested-jar
loader/URL stream handler and a concurrent second reader of the same jar; the
diagnostic bundle gives maintainers of both projects the evidence to decide
where the fix belongs.

## Usage

```sh
./run-repro.sh 200
```

This builds two fat jars and runs each `N` times (default 50) as a separate
`java -jar` process (a fresh JVM/classloader each time, exactly like a real
deploy/restart), across three arms:

- `loader-race-repro-buggy.jar` **with the APM agent** — reproduces the bug.
- `loader-race-repro-buggy.jar` **with `APM_OFF=true`** — control; the loader
  is still "buggy" but the agent is not attached, so the race is (near-)never
  hit.
- `loader-race-repro-fixed.jar` (built with `-Punpack=true`, using the
  `requiresUnpack` workaround described below) **with the APM agent** — verifies
  the fix holds even with the agent attached.

Each run prints `RACE_REPRODUCED: ...` and exits non-zero if that run hit the
race, or exits `0` if it was clean. The script tallies hits per variant.
Observed locally (macOS/arm64, JDK 25, idle machine, `hosts=6`):

```
buggy + APM agent                  : 6 / 150 hits   (~4%)
buggy + APM DISABLED (control)     : 0 / 150 hits
fixed (requiresUnpack) + APM agent : 0 / 150 hits
```

The buggy+APM reproductions include the driver's
`... stopped working. You may want to recreate the MongoClient` log line
followed by `NoClassDefFoundError: .../InternalStreamConnection` →
`ZipException: ZipFile closed`, firing on multiple `cluster-*` monitor threads
in the same millisecond.

The race is inherently timing-dependent (thread scheduling), so expect a
low-but-non-zero hit rate on the buggy+APM jar rather than a deterministic
every-time failure. The rate is also environment-sensitive: it is typically
higher on a fresh container boot (cold page cache, constrained CPU) than in a
warm local loop.

## Capturing a full diagnostic bundle for maintainers

The repro is instrumented (see `LoaderRaceDiagnostics.java`) to capture, on a
reproduced failure, everything needed to diagnose the root cause. The easiest
way to get a bundle is:

```sh
./capture-diagnostics.sh          # runs the buggy+APM arm until it reproduces, up to 400 tries
# or: ./capture-diagnostics.sh 1000
# or: HOSTS=12 ./capture-diagnostics.sh
```

On a hit it writes `diagnostics/hit-<timestamp>-pid<pid>/` containing:

| file | contents |
|------|----------|
| `forensic-report.txt` | analysed report: automated **root-cause verdict**, a "concurrent jar access at the moment of failure" section, the backing-file open/close ledger, `Cleaner` registration summary, full thread dump, GC/memory stats, JVM/agent metadata, and the raw failure stack traces |
| `threaddump-at-failure.txt` | full thread dump snapshotted at the **instant** the failure is first observed (before the monitor threads die) — the primary evidence |
| `stderr.log` | raw captured stderr (driver logs + original `NoClassDefFoundError`/`ZipFile closed` traces) |
| `classload.log` | `-Xlog:class+load` trace: which thread loaded which class, and when |
| `jvm.log` | `-Xlog:gc*,class+unload` trace |
| `repro.jfr` | Flight Recorder recording (open in JDK Mission Control) |

How the instrumentation works (no dependency on loader internals at compile
time — everything is set reflectively, and the repro still runs if a future
loader version removes these hooks):

- it taps `org.springframework.boot.loader.zip.FileDataBlock.tracker` (a
  package-private test hook) to record every backing-file channel open/close
  with the thread and whether it was a `Cleaner`/reference thread;
- it taps `org.springframework.boot.loader.ref.DefaultCleaner.tracker` to record
  which loader objects get registered with `java.lang.ref.Cleaner`;
- it detects the failure the instant it is written to stderr and immediately
  snapshots a full thread dump, then analyses that dump for the APM
  `IndyBootstrap`/`PackageScanner`/`ZipFileSystem` signature and for threads
  blocked on class-init monitors.

The report's automated verdict for the reproduced failure reads:

```
VERDICT: concurrent, independent open of the application fat jar by the Elastic APM
         agent while Spring Boot's loader was reading a class from the same jar.
  ...
  thread : "cluster-...-192.0.2.2:27017"  (an application/cluster-monitor thread)
  stack  : ...DefaultServerMonitor.run
           -> SLF4JLogger.error  (driver's first log call -> invokedynamic linkage)
           -> co.elastic.apm.agent.bci.IndyBootstrap.bootstrap
           -> co.elastic.apm.agent.util.PackageScanner.getFileSystem
           -> java.nio.file.FileSystems.newFileSystem
           -> jdk.nio.zipfs.ZipFileSystem.<init> / initCEN   (opens+scans the fat jar)
```

### Single-run manual capture

For a one-off, without the loop:

```sh
java -XX:+EnableDynamicAgentLoading \
  -Xlog:class+load=info:file=classload.log:uptime,tid \
  -jar build/libs/loader-race-repro-buggy.jar
# on a hit it prints: DIAGNOSTIC_REPORT: <path to the bundle dir>
grep -i "InternalStreamConnection\|mongodb-driver-core" classload.log
```

## What to send the maintainers

Attach one `diagnostics/hit-*/` bundle (it is self-contained and depends only on
public Maven Central artifacts), plus:

- **Spring Boot** (`spring-boot#43290`, or a new issue): the point is that the
  nested-jar loader / `jar:nested:` URL stream handler is not robust to the same
  jar being opened/read concurrently by a second, independent reader
  (`jdk.nio.zipfs`) in the same JVM. `forensic-report.txt` §2/§2b + the thread
  dump show it.
- **Elastic APM agent**: `PackageScanner` opening the application jar via
  `FileSystems.newFileSystem` from an application thread during `invokedynamic`
  linkage is the trigger; §2 names the exact call path.

Also state the versions (in `forensic-report.txt` §1): Spring Boot 4.0.6,
mongodb-driver 5.8.0, elastic-apm 1.56.0, plus the JDK/OS shown.

## On the `entryCompression = STORED` idea

An earlier hypothesis was that setting `entryCompression =
ZipEntryCompression.STORED` on `bootJar` would sidestep the race by avoiding
`ZipInflaterInputStream`. That is **not** a straightforward fix here: the nested
dependency jars (`mongodb-driver-core-*.jar`, `bson-*.jar`, ...) are already
STORED (uncompressed) inside the outer fat jar by default — the inflation that
actually races happens one level deeper, decompressing the individual
`.class` entries **inside** those nested dependency jars, which are DEFLATEd
when Maven Central publishes them. The app's own `bootJar` config cannot change
the compression of entries inside a pre-built dependency jar. `requiresUnpack`
(the `-Punpack=true` workaround here) sidesteps this correctly by extracting
those dependency jars to real files at launch, so their classes load off the
filesystem instead of through the nested-jar inflater. Treat `STORED` as
unverified/likely ineffective unless a run against a purpose-built variant
proves otherwise.

## Why a purpose-built jar

This repro is a tiny, self-contained fat jar rather than a real application so
that:

- it only depends on public Maven Central artifacts and can be shared as-is
  (e.g. attached to an upstream Spring Boot or Elastic APM issue),
- each iteration is fast enough to run hundreds of times in a loop,
- the only variables under test are the loader/jar-packaging behavior and the
  APM agent, not anything else in an application.
