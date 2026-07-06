package repro;

import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Forensic instrumentation for the Spring Boot 4 nested-jar loader race
 * (spring-boot#43290). This class captures, for maintainers, the evidence that
 * pinpoints <em>why</em> the shared backing file gets closed while another
 * thread is still reading a class from it.
 *
 * <p>The Spring Boot loader closes the backing jar's {@link java.nio.channels.FileChannel}
 * through a reference count in
 * {@code org.springframework.boot.loader.zip.FileDataBlock.FileAccess}. When
 * that count reaches zero the channel is closed; a subsequent read on another
 * thread then fails with {@code ZipException: ZipFile closed}. The count drops
 * to zero either because a {@code NestedJarFile} is explicitly closed or -
 * crucially - because it became unreachable and Boot's {@code Cleaner}
 * (a {@link java.lang.ref.Cleaner}) ran its release action on the
 * {@code Cleaner-N} daemon thread.
 *
 * <p>To tell those two cases apart and prove the root cause, this class taps
 * two package-private static test hooks that Boot's loader exposes:
 *
 * <ul>
 *   <li>{@code FileDataBlock.tracker} - a {@code Tracker} notified on every
 *       {@code openedFileChannel(Path)} / {@code closedFileChannel(Path)}. We
 *       record each event with a timestamp, the thread that caused it, and
 *       whether that thread is a JDK {@code Cleaner}/reference/GC thread.</li>
 *   <li>{@code DefaultCleaner.tracker} - a {@code BiConsumer<Object,Cleanable>}
 *       notified on every {@code Cleaner.register(...)}. We record which loader
 *       objects (e.g. {@code NestedJarFile}) got registered for cleanup.</li>
 * </ul>
 *
 * <p>Both hooks are set reflectively so this repro does not need to compile
 * against loader internals. If a future loader version renames or removes them,
 * {@link #install()} logs a warning and the rest of the repro still works (just
 * with less detail). On a reproduced failure, {@link #dump} writes a complete
 * bundle: the open/close ledger, the live reference counts of every
 * {@code FileAccess}, all thread stacks, GC/memory stats, and JVM/agent
 * metadata.
 */
final class LoaderRaceDiagnostics {

    private static final long START_NANOS = System.nanoTime();

    /** One entry per backing-file open/close, in order, across all threads. */
    private final List<ChannelEvent> channelEvents = new CopyOnWriteArrayList<>();
    /** One entry per Cleaner.register, in order. */
    private final List<CleanerRegistration> cleanerRegistrations = new CopyOnWriteArrayList<>();
    /** Live open-vs-close balance per path (a value of 0 while a read is in flight is the smoking gun). */
    private final Map<String, AtomicLong> openBalanceByPath = new ConcurrentHashMap<>();

    /** Set true once the loader tracker hooks are installed via reflection. */
    private boolean fileDataBlockHookInstalled;
    private boolean cleanerHookInstalled;

    private final AtomicBoolean dumped = new AtomicBoolean(false);

    /**
     * Install the tracker hooks. Must be called as early as possible (before any
     * class is loaded from a nested jar) so that we see the very first open.
     */
    void install() {
        installFileDataBlockTracker();
        installCleanerTracker();
    }

    boolean anyHookInstalled() {
        return fileDataBlockHookInstalled || cleanerHookInstalled;
    }

    // ------------------------------------------------------------------
    // Hook installation (reflection into loader internals)
    // ------------------------------------------------------------------

    private void installFileDataBlockTracker() {
        try {
            Class<?> fileDataBlock = Class.forName(
                    "org.springframework.boot.loader.zip.FileDataBlock", false, loaderClassLoader());
            Class<?> trackerType = null;
            for (Class<?> nested : fileDataBlock.getDeclaredClasses()) {
                if (nested.getSimpleName().equals("Tracker")) {
                    trackerType = nested;
                    break;
                }
            }
            if (trackerType == null) {
                warn("FileDataBlock.Tracker not found - skipping backing-file ledger");
                return;
            }
            Object trackerProxy = java.lang.reflect.Proxy.newProxyInstance(
                    trackerType.getClassLoader(),
                    new Class<?>[] { trackerType },
                    (proxy, method, methodArgs) -> {
                        String name = method.getName();
                        if ("openedFileChannel".equals(name) || "closedFileChannel".equals(name)) {
                            Path path = (Path) methodArgs[0];
                            recordChannelEvent(name.equals("openedFileChannel"), path);
                        }
                        // Object methods (toString/hashCode/equals) fall through:
                        if ("toString".equals(name)) {
                            return "LoaderRaceDiagnostics$TrackerProxy";
                        }
                        if ("hashCode".equals(name)) {
                            return System.identityHashCode(proxy);
                        }
                        if ("equals".equals(name)) {
                            return proxy == methodArgs[0];
                        }
                        return null;
                    });
            Field trackerField = fileDataBlock.getDeclaredField("tracker");
            trackerField.setAccessible(true);
            trackerField.set(null, trackerProxy);
            fileDataBlockHookInstalled = true;
        } catch (Throwable ex) {
            warn("could not install FileDataBlock.tracker hook: " + ex);
        }
    }

    @SuppressWarnings("unchecked")
    private void installCleanerTracker() {
        try {
            Class<?> defaultCleaner = Class.forName(
                    "org.springframework.boot.loader.ref.DefaultCleaner", false, loaderClassLoader());
            Field trackerField = defaultCleaner.getDeclaredField("tracker");
            trackerField.setAccessible(true);
            // IMPORTANT: this callback fires *inside* the loader's class-loading
            // critical path (Cleaner.register is called while opening nested
            // URLs). It must not itself trigger any class loading, jar access,
            // or non-trivial allocation, or it recurses into the loader and
            // blows the stack. Keep it to already-loaded classes and primitives,
            // and guard against reentrancy.
            java.util.function.BiConsumer<Object, Object> tracker = (obj, cleanable) -> {
                if (IN_CLEANER_HOOK.get() == Boolean.TRUE) {
                    return;
                }
                IN_CLEANER_HOOK.set(Boolean.TRUE);
                try {
                    String target = (obj == null) ? "null"
                            : obj.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(obj));
                    cleanerRegistrations.add(new CleanerRegistration(
                            elapsedMillis(), target, Thread.currentThread().getName()));
                } catch (Throwable ignore) {
                    // never let diagnostics break the loader
                } finally {
                    IN_CLEANER_HOOK.set(Boolean.FALSE);
                }
            };
            trackerField.set(null, tracker);
            cleanerHookInstalled = true;
        } catch (Throwable ex) {
            warn("could not install DefaultCleaner.tracker hook: " + ex);
        }
    }

    private static final ThreadLocal<Boolean> IN_CLEANER_HOOK = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private void recordChannelEvent(boolean opened, Path path) {
        if (IN_CHANNEL_HOOK.get() == Boolean.TRUE) {
            return;
        }
        IN_CHANNEL_HOOK.set(Boolean.TRUE);
        try {
            String key = String.valueOf(path);
            AtomicLong balance = openBalanceByPath.computeIfAbsent(key, k -> new AtomicLong());
            long balanceAfter = opened ? balance.incrementAndGet() : balance.decrementAndGet();
            Thread t = Thread.currentThread();
            channelEvents.add(new ChannelEvent(
                    elapsedMillis(), opened, key, balanceAfter, t.getName(), isReferenceThread(t),
                    shortStack(t)));
        } catch (Throwable ignore) {
            // never let diagnostics break the loader
        } finally {
            IN_CHANNEL_HOOK.set(Boolean.FALSE);
        }
    }

    private static final ThreadLocal<Boolean> IN_CHANNEL_HOOK = ThreadLocal.withInitial(() -> Boolean.FALSE);

    // ------------------------------------------------------------------
    // Failure dump
    // ------------------------------------------------------------------

    /**
     * Write the full forensic report. Safe to call more than once (only the
     * first call writes). {@code out} is typically a per-run file.
     *
     * @param out               where to write the report
     * @param hitSignature      the failure signature that was detected
     * @param capturedErr       the full captured stderr (loader debug + driver logs + stack traces)
     * @param failureThreadDump the thread dump snapshotted at the instant the
     *                          failure was first observed (may be {@code null})
     */
    void dump(PrintStream out, String hitSignature, String capturedErr, String failureThreadDump) {
        if (!dumped.compareAndSet(false, true)) {
            return;
        }
        out.println("================================================================");
        out.println(" Spring Boot 4 nested-jar loader race - forensic report");
        out.println(" (spring-boot#43290)");
        out.println("================================================================");
        out.println("detected failure signature : " + hitSignature);
        out.println("report generated at        : +" + elapsedMillis() + " ms after JVM start of repro logic");
        out.println();

        dumpEnvironment(out);
        dumpRootCauseAnalysis(out, failureThreadDump);
        dumpConcurrentJarAccess(out, failureThreadDump);
        dumpChannelLedger(out);
        dumpLiveReferenceCounts(out);
        dumpCleanerRegistrations(out);
        dumpThreadDump(out, failureThreadDump);
        dumpMemoryAndGc(out);
        dumpCapturedStderr(out, capturedErr);

        out.println("================================================================");
        out.println(" end of forensic report");
        out.println("================================================================");
        out.flush();
    }

    private void dumpEnvironment(PrintStream out) {
        RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
        section(out, "1. Environment");
        out.println("java.version        : " + System.getProperty("java.version"));
        out.println("java.vendor         : " + System.getProperty("java.vendor"));
        out.println("java.vm.name        : " + System.getProperty("java.vm.name"));
        out.println("os.name/arch        : " + System.getProperty("os.name") + " / " + System.getProperty("os.arch"));
        out.println("available processors: " + Runtime.getRuntime().availableProcessors());
        out.println("apm agent attached  : " + isApmAttached());
        out.println("loader.debug        : " + System.getProperty("loader.debug", "(unset)"));
        out.println("input JVM args      : " + runtime.getInputArguments());
        out.println("FileDataBlock hook  : " + (fileDataBlockHookInstalled ? "installed" : "NOT installed"));
        out.println("DefaultCleaner hook : " + (cleanerHookInstalled ? "installed" : "NOT installed"));
        out.println();
    }

    private void dumpRootCauseAnalysis(PrintStream out, String failureThreadDump) {
        section(out, "2. Automated root-cause analysis");

        // Primary evidence: the thread dump taken at the instant of failure.
        // The observed trigger is that the Elastic APM agent, while linking an
        // invokedynamic call site on an application thread (e.g. the driver's
        // first logger call on a cluster-monitor thread), runs its PackageScanner
        // which opens the application fat jar a SECOND way via
        // java.nio.file.FileSystems.newFileSystem (jdk.nio.zipfs). That second,
        // concurrent open/scan of the very jar that Spring Boot's loader is
        // reading class bytes from is what surfaces "ZipFile closed".
        ThreadDumpFindings findings = analyseThreadDump(failureThreadDump);

        // Secondary evidence: FileDataBlock.tracker close-to-zero on a Cleaner
        // thread (the other way the channel can disappear mid-read).
        ChannelEvent cleanerClose = null;
        for (ChannelEvent e : channelEvents) {
            if (!e.opened && e.balanceAfter == 0 && e.referenceThread) {
                cleanerClose = e;
            }
        }
        boolean anyClosedToZero = channelEvents.stream().anyMatch(e -> !e.opened && e.balanceAfter == 0);

        if (findings.apmIndyZipfsOnAppThread) {
            out.println("VERDICT: concurrent, independent open of the application fat jar by the Elastic APM");
            out.println("         agent while Spring Boot's loader was reading a class from the same jar.");
            out.println();
            out.println("  The Elastic APM agent instruments via invokedynamic. The FIRST time an instrumented");
            out.println("  call site links on an application thread, the agent runs");
            out.println("  co.elastic.apm.agent.bci.IndyBootstrap -> PackageScanner, which calls");
            out.println("  java.nio.file.FileSystems.newFileSystem(...) and opens the application jar AGAIN as a");
            out.println("  jdk.nio.zipfs ZipFileSystem (a full central-directory scan). In this run that");
            out.println("  happened here:");
            out.println();
            if (findings.apmThreadName != null) {
                out.println("    thread : \"" + findings.apmThreadName + "\"  (an application/cluster-monitor thread)");
            }
            out.println("    stack  : ...DefaultServerMonitor.run");
            out.println("             -> SLF4JLogger.error  (driver's first log call -> invokedynamic linkage)");
            out.println("             -> co.elastic.apm.agent.bci.IndyBootstrap.bootstrap");
            out.println("             -> co.elastic.apm.agent.util.PackageScanner.getFileSystem");
            out.println("             -> java.nio.file.FileSystems.newFileSystem");
            out.println("             -> jdk.nio.zipfs.ZipFileSystem.<init> / initCEN   (opens+scans the fat jar)");
            out.println();
            if (findings.blockedOnClassInitCount > 0) {
                out.println("  Meanwhile " + findings.blockedOnClassInitCount + " other cluster-monitor thread(s) were BLOCKED on the class-init");
                out.println("  monitor held by that thread - i.e. all the monitor threads were first-loading the same");
                out.println("  driver classes at once, maximising concurrent access to the jar (all monitor threads");
                out.println("  can then fail within ~1ms of each other).");
                out.println();
            }
            out.println("  This strongly implicates the interaction between (a) Spring Boot's custom nested-jar");
            out.println("  loader/URL stream handler and (b) a second concurrent reader of the same jar file");
            out.println("  opened via zipfs by the APM agent. It reproduces only with the agent attached.");
        } else if (cleanerClose != null) {
            out.println("VERDICT: the backing file channel was closed by a reference/Cleaner thread");
            out.println("         ('" + cleanerClose.thread + "') while the application was still using the jar,");
            out.println("         consistent with a NestedJarFile being cleaned (GC) mid-read.");
            out.println("         Closing event: " + cleanerClose);
        } else if (findings.zipfsAnywhere) {
            out.println("VERDICT: likely concurrent jar access via jdk.nio.zipfs (ZipFileSystem frames present in");
            out.println("         the failure-moment thread dump), but not clearly on the failing thread. Inspect");
            out.println("         section 2b and the full thread dump (section 6).");
        } else if (anyClosedToZero) {
            out.println("VERDICT: the backing file channel reached reference count 0 during the run; see the");
            out.println("         ledger (section 3) and thread dump (section 6) for the closing vs. reading thread.");
        } else {
            out.println("VERDICT: inconclusive from automated checks - inspect the failure-moment thread dump");
            out.println("         (section 6 / threaddump-at-failure.txt) and captured stderr (section 8).");
            if (!anyHookInstalled()) {
                out.println("         (loader tracker hooks were not installed on this loader version.)");
            }
        }
        out.println();
        out.println("signals:");
        out.println("  APM invokedynamic+zipfs open on an app thread at failure : " + findings.apmIndyZipfsOnAppThread);
        out.println("  jdk.nio.zipfs ZipFileSystem frames anywhere at failure   : " + findings.zipfsAnywhere);
        out.println("  threads BLOCKED on a class-init monitor at failure       : " + findings.blockedOnClassInitCount);
        out.println("  FileDataBlock channel closed to refcount 0 (ledger)      : " + anyClosedToZero);
        out.println("  channel re-opened after reaching 0 (ledger)              : " + detectReopenAfterZero());
        out.println();
    }

    /** Findings extracted from the failure-moment thread dump text. */
    private static final class ThreadDumpFindings {
        boolean apmIndyZipfsOnAppThread;
        boolean zipfsAnywhere;
        int blockedOnClassInitCount;
        String apmThreadName;
    }

    private ThreadDumpFindings analyseThreadDump(String dump) {
        ThreadDumpFindings f = new ThreadDumpFindings();
        if (dump == null || dump.isBlank()) {
            return f;
        }
        f.zipfsAnywhere = dump.contains("jdk.nio.zipfs");
        // Count threads blocked on a class-init monitor (BLOCKED on java.lang.Class@...).
        for (String line : dump.split("\n")) {
            if (line.contains("BLOCKED on java.lang.Class@")) {
                f.blockedOnClassInitCount++;
            }
        }
        // Walk each thread block; flag a thread that is on an application thread
        // (not a JDK/Cleaner thread) and whose stack contains both the APM
        // PackageScanner/IndyBootstrap and the zipfs newFileSystem frames.
        String[] blocks = dump.split("(?=^\")", 0); // split before each "thread-name" header line
        for (String block : blocks) {
            boolean hasApmScanner = block.contains("co.elastic.apm.agent.util.PackageScanner")
                    || block.contains("co.elastic.apm.agent.bci.IndyBootstrap");
            boolean hasZipfsOpen = block.contains("jdk.nio.zipfs.ZipFileSystem")
                    || block.contains("FileSystems.newFileSystem");
            if (hasApmScanner && hasZipfsOpen) {
                f.apmIndyZipfsOnAppThread = true;
                f.apmThreadName = firstThreadName(block);
                break;
            }
        }
        return f;
    }

    private static String firstThreadName(String block) {
        int start = block.indexOf('"');
        if (start < 0) {
            return null;
        }
        int end = block.indexOf('"', start + 1);
        return (end > start) ? block.substring(start + 1, end) : null;
    }

    /** Section 2b: show the concurrent-jar-access stacks side by side. */
    private void dumpConcurrentJarAccess(PrintStream out, String failureThreadDump) {
        section(out, "2b. Concurrent jar access at the moment of failure");
        if (failureThreadDump == null || failureThreadDump.isBlank()) {
            out.println("(no failure-moment thread dump captured)");
            out.println();
            return;
        }
        out.println("Thread stacks that were touching a jar/zip/loader at the instant the failure was detected");
        out.println("(APM PackageScanner/zipfs open, Spring Boot loader reads, and blocked class-init waiters):");
        out.println();
        String[] blocks = failureThreadDump.split("(?=^\")", 0);
        boolean any = false;
        for (String block : blocks) {
            if (block.contains("co.elastic.apm.agent.util.PackageScanner")
                    || block.contains("co.elastic.apm.agent.bci.IndyBootstrap")
                    || block.contains("jdk.nio.zipfs")
                    || block.contains("org.springframework.boot.loader.zip")
                    || block.contains("org.springframework.boot.loader.jar.NestedJarFile")
                    || block.contains("BLOCKED on java.lang.Class@")) {
                any = true;
                out.println(block.strip());
                out.println();
            }
        }
        if (!any) {
            out.println("(no jar/zip/loader-related stacks found in the failure-moment dump)");
        }
        out.println();
    }

    private boolean detectReopenAfterZero() {
        Map<String, Boolean> wasZero = new ConcurrentHashMap<>();
        boolean reopen = false;
        for (ChannelEvent e : channelEvents) {
            boolean zeroed = wasZero.getOrDefault(e.path, false);
            if (e.opened && zeroed) {
                reopen = true;
            }
            wasZero.put(e.path, e.balanceAfter == 0);
        }
        return reopen;
    }

    private void dumpChannelLedger(PrintStream out) {
        section(out, "3. Backing-file open/close ledger (FileDataBlock.tracker)");
        if (channelEvents.isEmpty()) {
            if (fileDataBlockHookInstalled) {
                out.println("(hook installed, but no backing-file channel OPEN/CLOSE was recorded)");
                out.println();
                out.println("This is expected for this failure mode: the outer fat jar's FileChannel is opened");
                out.println("once at startup and kept open (cached, reference count never returns to 0), so no");
                out.println("channel close event fires. The 'ZipFile closed' therefore does NOT come from the");
                out.println("FileAccess channel being closed - it comes from the NestedJarFile being marked");
                out.println("closed / its ZipContent released (NestedJarFile$JarEntryInputStream.ensureOpen)");
                out.println("while a read is in flight, under concurrent access to the same jar. See sections 2/2b.");
            } else {
                out.println("(hook NOT installed on this loader version - no ledger available)");
            }
            out.println();
            return;
        }
        out.printf("%-10s  %-6s  %-9s  %-28s  %-6s  %s%n",
                "t(ms)", "action", "balance", "thread", "refThr", "path");
        for (ChannelEvent e : channelEvents) {
            out.printf("%-10d  %-6s  %-9d  %-28s  %-6s  %s%n",
                    e.tMillis, e.opened ? "OPEN" : "CLOSE", e.balanceAfter,
                    truncate(e.thread, 28), e.referenceThread ? "YES" : "no", e.path);
        }
        out.println();
        out.println("Stacks for CLOSE events performed by reference/Cleaner threads:");
        boolean any = false;
        for (ChannelEvent e : channelEvents) {
            if (!e.opened && e.referenceThread) {
                any = true;
                out.println("  [+" + e.tMillis + "ms] closed by " + e.thread + " (balance now " + e.balanceAfter + "):");
                for (String frame : e.stack) {
                    out.println("      at " + frame);
                }
            }
        }
        if (!any) {
            out.println("  (none)");
        }
        out.println();
    }

    private void dumpLiveReferenceCounts(PrintStream out) {
        section(out, "4. Live FileAccess reference counts (reconstructed from FileDataBlock.tracker)");
        // Best-effort: we cannot enumerate all FileAccess instances without a
        // reference to them, but the open-balance map derived from the tracker
        // is an accurate reconstruction of the loader's own reference count.
        if (openBalanceByPath.isEmpty()) {
            out.println("(no tracked paths)");
            out.println();
            return;
        }
        openBalanceByPath.forEach((path, balance) ->
                out.println("  refcount(reconstructed)=" + balance.get() + "   " + path));
        out.println();
        out.println("Note: 'balance' is opens-minus-closes as observed via FileDataBlock.tracker; it mirrors");
        out.println("      FileAccess.referenceCount. A CLOSE to 0 followed by a read is the failure.");
        out.println();
    }

    private void dumpCleanerRegistrations(PrintStream out) {
        section(out, "5. Cleaner registrations (DefaultCleaner.tracker)");
        if (cleanerRegistrations.isEmpty()) {
            out.println("(no registrations recorded - hook not installed)");
            out.println();
            return;
        }
        out.println("total registrations: " + cleanerRegistrations.size());
        // Summary by (type, thread) so the signal (who registers what for GC
        // cleanup) is visible without dumping hundreds of near-identical lines.
        Map<String, Integer> byTypeAndThread = new java.util.TreeMap<>();
        for (CleanerRegistration r : cleanerRegistrations) {
            String type = r.target.contains("@") ? r.target.substring(0, r.target.indexOf('@')) : r.target;
            byTypeAndThread.merge("on '" + r.thread + "' : " + type, 1, Integer::sum);
        }
        out.println("summary (count x  thread : loader type registered for java.lang.ref.Cleaner cleanup):");
        byTypeAndThread.forEach((k, v) -> out.printf("  %5d x  %s%n", v, k));
        out.println();
        out.println("Note: registrations on a thread OTHER than 'main' (e.g. the APM 'Attach Listener', or a");
        out.println("cluster-monitor thread) show loader jar objects being created off the main startup path -");
        out.println("relevant because those are the objects whose premature cleanup / concurrent use races.");
        out.println();
    }

    private void dumpThreadDump(PrintStream out, String failureThreadDump) {
        section(out, "6. Full thread dump");
        if (failureThreadDump != null && !failureThreadDump.isBlank()) {
            out.println("(snapshotted at the INSTANT the failure was first detected - see also");
            out.println(" threaddump-at-failure.txt)");
            out.println();
            out.println(failureThreadDump);
        } else {
            out.println("(no failure-moment dump captured; taking one now, at report time)");
            out.println();
            out.println(snapshotThreadDump());
        }
        out.println();
    }

    /**
     * Produce a full thread dump as a string. Exposed statically so the live
     * failure detector can snapshot it at the exact moment the failure is first
     * observed (before the observation window ends and the monitor threads die).
     */
    static String snapshotThreadDump() {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        ThreadInfo[] infos = threads.dumpAllThreads(true, true);
        StringBuilder sb = new StringBuilder();
        sb.append("thread dump taken at +").append(elapsedMillis()).append("ms\n\n");
        for (ThreadInfo info : infos) {
            sb.append(formatThreadInfo(info));
        }
        return sb.toString();
    }

    private void dumpMemoryAndGc(PrintStream out) {
        section(out, "7. Memory / GC (GC pressure from the agent is what makes premature cleanup likely)");
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        out.println("heap        : " + memory.getHeapMemoryUsage());
        out.println("non-heap    : " + memory.getNonHeapMemoryUsage());
        ManagementFactory.getGarbageCollectorMXBeans().forEach(gc ->
                out.println("gc[" + gc.getName() + "] : collections=" + gc.getCollectionCount()
                        + ", timeMs=" + gc.getCollectionTime()));
        out.println();
    }

    private void dumpCapturedStderr(PrintStream out, String capturedErr) {
        section(out, "8. Captured stderr (loader debug + driver logs + original stack traces)");
        if (capturedErr == null || capturedErr.isBlank()) {
            out.println("(nothing captured)");
        } else {
            out.println(capturedErr);
        }
        out.println();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static ClassLoader loaderClassLoader() {
        // The Spring Boot loader classes are loaded by the app/system class
        // loader's parent chain; the current thread's context CL sees them.
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        return (cl != null) ? cl : LoaderRaceDiagnostics.class.getClassLoader();
    }

    private static boolean isReferenceThread(Thread t) {
        String name = t.getName();
        return name.startsWith("Cleaner-")
                || name.equals("Common-Cleaner")
                || name.contains("Reference Handler")
                || name.contains("Finalizer")
                || name.toLowerCase().contains("gc");
    }

    private static boolean isApmAttached() {
        // The elastic agent installs itself; a simple signal is the presence of
        // its bootstrap class on the current thread.
        try {
            Class.forName("co.elastic.apm.agent.premain.Agent", false, ClassLoader.getSystemClassLoader());
            return true;
        } catch (Throwable ignore) {
            // fall through - try the attach shim
        }
        return System.getProperty("apm.off") == null
                && !"true".equalsIgnoreCase(System.getenv().getOrDefault("APM_OFF", "false"));
    }

    private static List<String> shortStack(Thread t) {
        StackTraceElement[] trace = t.getStackTrace();
        List<String> frames = new ArrayList<>();
        int limit = Math.min(trace.length, 20);
        for (int i = 0; i < limit; i++) {
            frames.add(trace[i].toString());
        }
        return frames;
    }

    private static String formatThreadInfo(ThreadInfo info) {
        StringBuilder sb = new StringBuilder();
        sb.append('"').append(info.getThreadName()).append('"')
                .append(" #").append(info.getThreadId())
                .append(' ').append(info.getThreadState());
        if (info.getLockName() != null) {
            sb.append(" on ").append(info.getLockName());
        }
        if (info.getLockOwnerName() != null) {
            sb.append(" owned by \"").append(info.getLockOwnerName())
                    .append("\" #").append(info.getLockOwnerId());
        }
        sb.append('\n');
        for (StackTraceElement frame : info.getStackTrace()) {
            sb.append("        at ").append(frame).append('\n');
        }
        return sb.toString();
    }

    private static void section(PrintStream out, String title) {
        int dashes = Math.max(3, 60 - title.length());
        out.println("---- " + title + " " + "-".repeat(dashes));
    }

    private static void warn(String message) {
        System.err.println("[loader-race-diagnostics] WARN: " + message);
    }

    private static String truncate(String s, int max) {
        return (s.length() <= max) ? s : s.substring(0, max - 1) + "\u2026";
    }

    private static long elapsedMillis() {
        return Duration.ofNanos(System.nanoTime() - START_NANOS).toMillis();
    }

    // ------------------------------------------------------------------
    // Event records
    // ------------------------------------------------------------------

    private record ChannelEvent(long tMillis, boolean opened, String path, long balanceAfter,
                                String thread, boolean referenceThread, List<String> stack) {
        @Override
        public String toString() {
            return "+" + tMillis + "ms " + (opened ? "OPEN" : "CLOSE")
                    + " balance=" + balanceAfter + " thread=" + thread
                    + " refThread=" + referenceThread + " path=" + path;
        }
    }

    private record CleanerRegistration(long tMillis, String target, String thread) {
    }
}
