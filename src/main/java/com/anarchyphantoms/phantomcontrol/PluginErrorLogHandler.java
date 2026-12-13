package com.anarchyphantoms.phantomcontrol;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

/**
 * Turns every WARNING or SEVERE line AnarchyPhantoms writes to the server log
 * into a {@link PhantomEvent} ({@code PLUGIN_WARNING} / {@code PLUGIN_ERROR}),
 * so it's stored in Plan's database next to phantom activity: same event log,
 * same build-hash stamp, lifetime counts in the server totals, and its own
 * table in the Plan panel. The console output itself is untouched.
 *
 * <p>Attached to the plugin's own logger and to the
 * {@value #PACKAGE_LOGGER} package logger (which catches classes that use
 * {@code Logger.getLogger(SomeClass.class.getName())}, like
 * PhantomStatsTracker). INFO and below are ignored.
 *
 * <p>Controlled by {@code plan-integration.log-errors} (default on) and
 * {@code /ap errorlog <on|off>}; checked on every record, so toggling takes
 * effect immediately. Like every other event, it only reaches a database while
 * the Plan integration is running; otherwise the tracker drops it.
 *
 * <p><b>Startup:</b> attached first thing in onEnable, before the stats
 * tracker or the Plan connection exist, so that config and build-info
 * warnings from startup aren't missed. Until {@link #start} is called, records
 * are held in a small buffer and then replayed.
 *
 * <p><b>Safety:</b> publish never throws, never does I/O, and ignores records
 * logged while it is itself publishing (e.g. the event buffer warning that it
 * is full), so it can't recurse. At most {@value #MAX_EVENTS_PER_MINUTE}
 * events a minute are recorded, so a warning repeated every tick can't flood
 * Plan's database or push phantom events out of the buffer; the rest are
 * counted as suppressed (shown by {@code /ap errorlog}).
 *
 * <p>Plan-free on purpose, so it loads without Plan.
 */
final class PluginErrorLogHandler extends Handler {

    static final String PACKAGE_LOGGER = "com.anarchyphantoms.phantomcontrol";
    static final int MAX_EVENTS_PER_MINUTE = 30;
    static final int STARTUP_BUFFER_LIMIT = 100;

    private static final long RATE_WINDOW_MILLIS = 60_000L;
    private static final String PLUGIN_PREFIX = "[AnarchyPhantoms]";
    private static final String OWN_CODE_PREFIX = "com.anarchyphantoms.";

    /** formatMessage only: fills in {0}-style parameters. Synchronized internally. */
    private static final Formatter MESSAGE_FORMATTER = new SimpleFormatter();

    private record Pending(boolean severe, String message, long atMillis) {
    }

    private final BooleanSupplier enabled;
    private final List<Logger> attachedTo = new CopyOnWriteArrayList<>();

    /** Set while this thread is inside publish, so anything logged meanwhile is ignored. Removed after, to not pin the classloader. */
    private final ThreadLocal<Boolean> publishing = new ThreadLocal<>();

    private final Object lock = new Object();
    /** Records seen before {@link #start}; null afterwards. Guarded by {@link #lock}. */
    private List<Pending> startupBuffer = new ArrayList<>();
    private volatile PhantomStatsTracker tracker;
    /** The same record reaches us twice if a logger we're attached to is a child of another; skip the repeat. */
    private volatile LogRecord lastRecord;

    private long windowStartMillis;
    private int recordedInWindow;

    private final AtomicLong recorded = new AtomicLong();
    private final AtomicLong suppressed = new AtomicLong();

    /** @param enabled whether recording is currently switched on; read on every record. */
    PluginErrorLogHandler(BooleanSupplier enabled) {
        this.enabled = enabled;
        setLevel(Level.WARNING);
    }

    /** Attaches to the plugin's logger and the package logger. */
    void install(Logger pluginLogger) {
        attach(pluginLogger);
        Logger packageLogger = Logger.getLogger(PACKAGE_LOGGER);
        if (packageLogger != pluginLogger) {
            attach(packageLogger);
        }
    }

    /** Also keeps a strong reference: JUL only holds named loggers weakly, and would otherwise drop the handler with them. */
    void attach(Logger logger) {
        logger.addHandler(this);
        attachedTo.add(logger);
    }

    /**
     * From now on, records go straight to {@code tracker}; anything buffered
     * since {@link #install} is replayed first (if recording is switched on).
     */
    void start(PhantomStatsTracker tracker) {
        List<Pending> buffered;
        synchronized (lock) {
            this.tracker = tracker;
            buffered = startupBuffer;
            startupBuffer = null;
        }
        if (buffered == null) {
            return;
        }
        publishing.set(Boolean.TRUE);
        try {
            for (Pending pending : buffered) {
                deliver(tracker, pending);
            }
        } finally {
            publishing.remove();
        }
    }

    /** onDisable: detach from every logger, so a plugin reload doesn't leave a stale handler behind. */
    void uninstall() {
        for (Logger logger : attachedTo) {
            logger.removeHandler(this);
        }
        attachedTo.clear();
        tracker = null;
    }

    @Override
    public void publish(LogRecord record) {
        if (record == null || !isLoggable(record) || record == lastRecord || publishing.get() != null) {
            return;
        }
        lastRecord = record;
        publishing.set(Boolean.TRUE);
        try {
            Pending pending = new Pending(record.getLevel().intValue() >= Level.SEVERE.intValue(),
                    describe(record), record.getMillis());
            PhantomStatsTracker target;
            synchronized (lock) {
                if (startupBuffer != null) {
                    if (startupBuffer.size() < STARTUP_BUFFER_LIMIT) {
                        startupBuffer.add(pending);
                    } else {
                        suppressed.incrementAndGet();
                    }
                    return;
                }
                target = tracker;
            }
            if (target != null) {
                deliver(target, pending);
            }
        } catch (RuntimeException ignored) {
            // Recording a problem must never become a problem of its own.
        } finally {
            publishing.remove();
        }
    }

    private void deliver(PhantomStatsTracker target, Pending pending) {
        if (!enabled.getAsBoolean()) {
            return;
        }
        if (!admit(System.currentTimeMillis())) {
            suppressed.incrementAndGet();
            return;
        }
        target.recordPluginProblem(pending.severe(), pending.message(), pending.atMillis());
        recorded.incrementAndGet();
    }

    /** Fixed one-minute windows of at most MAX_EVENTS_PER_MINUTE. */
    private boolean admit(long now) {
        synchronized (lock) {
            if (now - windowStartMillis >= RATE_WINDOW_MILLIS || now < windowStartMillis) {
                windowStartMillis = now;
                recordedInWindow = 0;
            }
            if (recordedInWindow >= MAX_EVENTS_PER_MINUTE) {
                return false;
            }
            recordedInWindow++;
            return true;
        }
    }

    /**
     * One line for the event log: the message (parameters filled in, plugin
     * prefix removed, whitespace collapsed), then the exception if any, e.g.
     * "Could not write 3 phantom event(s) ... | IllegalStateException: Plan's
     * database failed (PlanStatsRepository.java:718)". The repository trims
     * it to fit its column, so the most useful parts come first.
     */
    static String describe(LogRecord record) {
        String message = stripPluginPrefix(collapseWhitespace(MESSAGE_FORMATTER.formatMessage(record)));
        Throwable thrown = record.getThrown();
        if (thrown == null) {
            return message.isEmpty() ? "(no message)" : message;
        }
        String summary = summarize(thrown);
        return message.isEmpty() ? summary : message + " | " + summary;
    }

    /** "Type: message (File.java:line)", naming the root cause too if it differs, and the first frame in our own code. */
    static String summarize(Throwable thrown) {
        Throwable root = thrown;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        StringBuilder text = new StringBuilder(oneLine(thrown));
        if (root != thrown) {
            text.append(" | caused by ").append(oneLine(root));
        }
        String frame = firstOwnFrame(root);
        if (frame == null) {
            frame = firstOwnFrame(thrown);
        }
        if (frame != null) {
            text.append(" (").append(frame).append(')');
        }
        return text.toString();
    }

    private static String oneLine(Throwable throwable) {
        String message = throwable.getMessage();
        return throwable.getClass().getSimpleName()
                + (message != null && !message.isBlank() ? ": " + collapseWhitespace(message) : "");
    }

    private static String firstOwnFrame(Throwable throwable) {
        for (StackTraceElement frame : throwable.getStackTrace()) {
            if (frame.getClassName().startsWith(OWN_CODE_PREFIX) && frame.getFileName() != null) {
                return frame.getFileName() + ":" + frame.getLineNumber();
            }
        }
        return null;
    }

    /** Bukkit's PluginLogger, and some of our own messages, start with "[AnarchyPhantoms] "; the event log doesn't need it. */
    private static String stripPluginPrefix(String message) {
        String result = message;
        while (result.startsWith(PLUGIN_PREFIX)) {
            result = result.substring(PLUGIN_PREFIX.length()).stripLeading();
        }
        return result;
    }

    private static String collapseWhitespace(String text) {
        return text == null ? "" : text.strip().replaceAll("\\s+", " ");
    }

    /** Problems recorded as events this session. */
    long recordedCount() {
        return recorded.get();
    }

    /** Problems not recorded because of the rate limit or a full startup buffer. */
    long suppressedCount() {
        return suppressed.get();
    }

    @Override
    public void flush() {
        // Nothing buffered here once started: the tracker hands events straight on.
    }

    @Override
    public void close() {
        uninstall();
    }
}
