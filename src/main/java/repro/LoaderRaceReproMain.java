package repro;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;

import co.elastic.apm.attach.ElasticApmAttacher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Minimal, MongoDB-network-independent reproduction of the Spring Boot 4
 * nested-jar loader race (spring-boot#43290).
 *
 * <p>Creating a {@link MongoClient} against a multi-host replica-set
 * connection string immediately spins up one cluster-monitor thread per host.
 * Each of those threads tries to load {@code mongodb-driver-core} classes
 * (e.g. {@code InternalStreamConnection}) for the very first time at (almost)
 * the same instant - this happens in {@code InternalStreamConnectionFactory
 * .create()}, *before* any socket connect is attempted. That concurrent
 * first-load is exactly the trigger for the loader race, so:
 *
 * <ul>
 *   <li>no real MongoDB server needs to be reachable (the dummy hosts below
 *       use the reserved TEST-NET-1 range, RFC 5737, so connection attempts
 *       fail fast and harmlessly, long after the class-loading race window)</li>
 *   <li>no Spring context, cloud access, or application code is required</li>
 * </ul>
 *
 * <p><b>Elastic APM agent.</b> This repro attaches the Elastic APM Java agent
 * at runtime from within {@code main()} via {@code ElasticApmAttacher.attach()}
 * <em>before</em> the Mongo client (and its cluster-monitor threads) start,
 * because in practice the race only reproduces with the agent attached. The
 * agent instruments via {@code invokedynamic}: the first time an instrumented
 * call site links on an application thread (e.g. the driver's first
 * {@code logger.error(...)} call on a cluster-monitor thread), the agent runs
 * {@code co.elastic.apm.agent.bci.IndyBootstrap -> PackageScanner}, which calls
 * {@code java.nio.file.FileSystems.newFileSystem(...)} and opens the
 * application fat jar <em>a second, independent time</em> as a
 * {@code jdk.nio.zipfs.ZipFileSystem}. That second concurrent reader of the
 * same jar - alongside Spring Boot's own nested-jar loader reading class bytes
 * from it - is what surfaces {@code ZipFile closed} / {@code NoClassDefFoundError}.
 * Set {@code APM_OFF=true} (env) or {@code -Dapm.off=true} to skip attachment
 * and compare hit rates with vs. without the agent. (See {@link LoaderRaceDiagnostics}
 * and the generated forensic report for the full evidence.)
 *
 * <p><b>Usage:</b> this class must be run as the {@code Main-Class} of a
 * Spring Boot fat jar (see build.gradle in this directory), so that it is
 * loaded through the real {@code JarLauncher} / nested-jar mechanism -
 * running it directly on a plain classpath would never exhibit the bug.
 * Build both the "buggy" (default) and "fixed" ({@code -Punpack=true}) jar
 * variants and run each in a loop to compare failure rates:
 *
 * <pre>
 *   ./run-repro.sh 200
 * </pre>
 *
 * <p>Exit code {@code 1} + stdout line starting with {@code RACE_REPRODUCED}
 * means this run hit the bug; exit code {@code 0} means this run was clean.
 * Because the race is timing-dependent, expect a non-zero but non-100% hit
 * rate on the "buggy" jar, and (ideally) zero hits on the "fixed" jar.
 */
public final class LoaderRaceReproMain {

    // Signatures that indicate the nested-jar loader race fired. The failure
    // shows NoClassDefFoundError at the top, caused by ZipException:
    // "ZipFile closed" / IOException: "Stream closed" deeper down. With the APM
    // agent active the same underlying failure can also surface through a
    // slightly different frame, so we match any of these root-cause markers,
    // not just NoClassDefFoundError.
    private static final String[] FAILURE_SIGNATURES = {
            "NoClassDefFoundError",
            "ZipFile closed",
            "Stream closed",
            "zip file closed",
    };
    // A replica-set connection string with N hosts starts N cluster-monitor
    // threads, each first-loading the same driver classes at once. Bump via
    // -Dhosts=N to increase contention (more concurrent first-time class
    // loaders) if the race does not reproduce reliably on a given machine.
    private static final int HOST_COUNT = Integer.getInteger("hosts", 3);
    private static final int OBSERVATION_WINDOW_MILLIS = 2000;

    public static void main(String[] args) throws Exception {
        // Install the loader-internals forensic hooks (FileDataBlock.tracker /
        // DefaultCleaner.tracker) BEFORE anything is loaded from a nested jar,
        // so we observe the very first backing-file open. See
        // LoaderRaceDiagnostics for what is captured and why.
        LoaderRaceDiagnostics diagnostics = new LoaderRaceDiagnostics();
        diagnostics.install();

        // The failure surfaces on background cluster-monitor threads and is
        // logged (not thrown to us). We detect the signature the instant it is
        // written to stderr and snapshot the thread dump + ledgers immediately,
        // while the JVM is still in the failed state. capturedErr keeps the full
        // stderr for the report; hitSignature is set by the live detector.
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        AtomicReference<String> hitSignature = new AtomicReference<>();
        // Snapshot of the thread dump taken exactly when the failure is first
        // observed (before the observation window ends and threads die/settle).
        AtomicReference<String> failureMomentThreadDump = new AtomicReference<>();

        Consumer<String> onFailureSignature = sig -> {
            if (hitSignature.compareAndSet(null, sig)) {
                // Capture volatile state right now, at the moment of failure.
                failureMomentThreadDump.set(LoaderRaceDiagnostics.snapshotThreadDump());
            }
        };
        System.setErr(new TeePrintStream(System.err, captured, FAILURE_SIGNATURES, onFailureSignature));

        // Attach the Elastic APM agent BEFORE the Mongo client (and its
        // cluster-monitor threads) start. The agent's invokedynamic bootstrap
        // later opens the application jar a second time via jdk.nio.zipfs while
        // the loader is reading driver classes from it - the concurrent second
        // reader that triggers the loader race. Set APM_OFF=true / -Dapm.off=true
        // to skip and compare hit rates.
        boolean apmOff = Boolean.parseBoolean(
                System.getProperty("apm.off", System.getenv().getOrDefault("APM_OFF", "false")));
        if (apmOff) {
            System.out.println("APM agent: NOT attached (APM_OFF set)");
        } else {
            attachApmAgent();
            System.out.println("APM agent: attached via ElasticApmAttacher.attach()");
        }

        String uri = buildDummyReplicaSetUri();
        System.out.println("Connecting MongoClient to " + uri + " (hosts are intentionally unreachable)");

        MongoClientSettings settings = MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(uri))
                .build();

        try (MongoClient client = MongoClients.create(settings)) {
            // No operation is issued - background cluster-monitor threads
            // start as soon as the client is created. Give them a short
            // window to spin up and race on their first class load. Stop early
            // if the failure is detected so we dump promptly.
            long deadline = System.nanoTime() + OBSERVATION_WINDOW_MILLIS * 1_000_000L;
            while (System.nanoTime() < deadline && hitSignature.get() == null) {
                Thread.sleep(20);
            }
        }

        System.err.flush();
        String output = captured.toString(StandardCharsets.UTF_8);
        // Fallback: if the streaming detector missed it (e.g. multi-byte split),
        // scan the full captured buffer once more.
        if (hitSignature.get() == null) {
            for (String sig : FAILURE_SIGNATURES) {
                if (output.contains(sig)) {
                    hitSignature.compareAndSet(null, sig);
                    break;
                }
            }
        }

        String sig = hitSignature.get();
        if (sig != null) {
            Path reportDir = writeReport(diagnostics, sig, output, failureMomentThreadDump.get());
            System.out.println("RACE_REPRODUCED: '" + sig + "' observed in a cluster-monitor thread");
            System.out.println("DIAGNOSTIC_REPORT: " + reportDir.toAbsolutePath());
        } else {
            System.out.println("no failure observed this run");
        }

        System.exit(sig != null ? 1 : 0);
    }

    /**
     * Write the forensic bundle for a reproduced failure into a timestamped
     * directory (under {@code -Dreport.dir}, default {@code ./diagnostics}).
     * Returns the directory that was written.
     */
    private static Path writeReport(LoaderRaceDiagnostics diagnostics, String sig,
                                    String capturedErr, String failureMomentThreadDump) throws IOException {
        Path baseDir = Paths.get(System.getProperty("report.dir", "diagnostics"));
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
        Path reportDir = baseDir.resolve("hit-" + stamp + "-pid" + ProcessHandle.current().pid());
        Files.createDirectories(reportDir);

        Path reportFile = reportDir.resolve("forensic-report.txt");
        try (PrintStream ps = new PrintStream(Files.newOutputStream(reportFile), true, StandardCharsets.UTF_8)) {
            diagnostics.dump(ps, sig, capturedErr, failureMomentThreadDump);
        }

        // Also drop the "at failure moment" thread dump separately - it is the
        // most time-sensitive artifact and easiest to diff against section 6.
        if (failureMomentThreadDump != null) {
            Files.writeString(reportDir.resolve("threaddump-at-failure.txt"), failureMomentThreadDump);
        }
        // Raw captured stderr as its own file for convenience.
        Files.writeString(reportDir.resolve("stderr.log"), capturedErr == null ? "" : capturedErr);
        return reportDir;
    }

    /**
     * Self-attach the Elastic APM agent at runtime from within {@code main()}.
     * We pass a minimal config so the agent does not need to reach a real APM
     * server: {@code recording=false} and {@code disable_send=true} keep it from
     * exporting data, but crucially it is still {@code instrument=true} so the
     * agent's instrumentation (and its {@code invokedynamic} bootstrap, which
     * opens the application jar via {@code jdk.nio.zipfs}) is actually active -
     * that activity, not the data export, is what exercises the race.
     */
    private static void attachApmAgent() {
        Map<String, String> config = new HashMap<>();
        config.put("service_name", "loader-race-repro");
        config.put("instrument", "true");
        config.put("recording", "false");
        config.put("disable_send", "true");
        config.put("central_config", "false");
        config.put("cloud_provider", "NONE");
        config.put("log_level", "OFF");
        ElasticApmAttacher.attach(config);
    }

    private static String buildDummyReplicaSetUri() {
        StringBuilder hosts = new StringBuilder();
        for (int i = 1; i <= HOST_COUNT; i++) {
            if (i > 1) {
                hosts.append(',');
            }
            // 192.0.2.0/24 (TEST-NET-1, RFC 5737) is reserved for documentation/
            // examples and never routed - connections fail fast without any
            // real unreachable-host network delay.
            hosts.append("192.0.2.").append(i).append(":27017");
        }
        return "mongodb://" + hosts + "/?replicaSet=rs0"
                + "&serverSelectionTimeoutMS=1500"
                + "&connectTimeoutMS=500"
                // long heartbeat interval: we only care about each monitor
                // thread's *first* connection attempt, not steady-state retries
                + "&heartbeatFrequencyMS=100000";
    }

    /**
     * A {@link PrintStream} that tees everything to the real stderr (for human
     * inspection) and to an in-memory buffer (for the report), while also
     * scanning the byte stream for any of the failure signatures. The first
     * time a signature is seen, {@code onSignature} is invoked so the caller can
     * snapshot volatile state at the exact moment of failure.
     */
    private static final class TeePrintStream extends PrintStream {
        private final PrintStream primary;
        private final ByteArrayOutputStream buffer;
        private final String[] signatures;
        private final Consumer<String> onSignature;
        private volatile boolean signalled;
        // Rolling tail of recent output so a signature split across write()
        // calls is still detected.
        private final StringBuilder tail = new StringBuilder();

        TeePrintStream(PrintStream primary, ByteArrayOutputStream buffer,
                       String[] signatures, Consumer<String> onSignature) {
            super(buffer, true, StandardCharsets.UTF_8);
            this.primary = primary;
            this.buffer = buffer;
            this.signatures = signatures;
            this.onSignature = onSignature;
        }

        @Override
        public void write(byte[] buf, int off, int len) {
            super.write(buf, off, len);
            primary.write(buf, off, len);
            primary.flush();
            scan(new String(buf, off, len, StandardCharsets.UTF_8));
        }

        @Override
        public void write(int b) {
            super.write(b);
            primary.write(b);
            primary.flush();
            scan(String.valueOf((char) b));
        }

        private void scan(String chunk) {
            if (signalled) {
                return;
            }
            synchronized (tail) {
                tail.append(chunk);
                // Keep a bounded window (longest signature is short).
                if (tail.length() > 512) {
                    tail.delete(0, tail.length() - 512);
                }
                String window = tail.toString();
                for (String sig : signatures) {
                    if (window.contains(sig)) {
                        signalled = true;
                        onSignature.accept(sig);
                        return;
                    }
                }
            }
        }
    }
}
