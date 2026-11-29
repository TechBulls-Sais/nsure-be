package com.nsure.ops.jobs;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.function.Consumer;

/**
 * NS-OPS-001: what a scheduled job tells the job-run registry while it runs — how many records it read, processed and
 * failed, the control total of the amounts it produced, and checkpoints after each committed chunk — and what the
 * registry tells the job: its business date, its input cut-off and the checkpoint an earlier failed run of the same
 * day reached, so a restart resumes after it instead of starting again.
 *
 * <p>Outside a registered run (a direct call, a test) every method is harmless: counts are dropped, the cut-off is
 * the start of the business day and there is nothing to resume.
 */
public final class JobContext {

    static final ThreadLocal<Run> CURRENT = new ThreadLocal<>();

    private JobContext() {
    }

    /** One run's counters; written to {@code ops_job_run} when it ends and to the checkpoint row as it goes. */
    static final class Run {
        final String job;
        final String runRef;
        final LocalDate asOf;
        final LocalDateTime cutoff;
        final String resumeAfter;
        final Consumer<Run> checkpointWriter;
        long read;
        long processed;
        long failed;
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        String lastCheckpoint;

        Run(String job, String runRef, LocalDate asOf, LocalDateTime cutoff, String resumeAfter,
                Consumer<Run> checkpointWriter) {
            this.job = job;
            this.runRef = runRef;
            this.asOf = asOf;
            this.cutoff = cutoff;
            this.resumeAfter = resumeAfter;
            this.checkpointWriter = checkpointWriter;
        }
    }

    /** True inside a run the registry records. */
    public static boolean active() {
        return CURRENT.get() != null;
    }

    /** The run's business date (today's business date outside a run). */
    public static LocalDate asOf() {
        Run run = CURRENT.get();
        return run == null ? com.nsure.common.BusinessTime.today() : run.asOf;
    }

    /**
     * Input recorded after this moment (server clock) belongs to the next business day's run. Outside a run, the start
     * of today's business date.
     */
    public static LocalDateTime inputCutoff() {
        Run run = CURRENT.get();
        return run != null && run.cutoff != null ? run.cutoff
                : com.nsure.common.BusinessTime.today().atStartOfDay(com.nsure.common.BusinessTime.zone())
                        .withZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime();
    }

    /** The checkpoint key an earlier failed run of this job on this business date committed, else null. */
    public static String resumeAfter() {
        Run run = CURRENT.get();
        return run == null ? null : run.resumeAfter;
    }

    public static void read(long n) {
        Run run = CURRENT.get();
        if (run != null) {
            run.read += n;
        }
    }

    public static void processed(long n) {
        Run run = CURRENT.get();
        if (run != null) {
            run.processed += n;
        }
    }

    public static void failed(long n) {
        Run run = CURRENT.get();
        if (run != null) {
            run.failed += n;
        }
    }

    /** Adds to the run's control total (money; never binary floating point). */
    public static void total(BigDecimal amount) {
        Run run = CURRENT.get();
        if (run != null && amount != null) {
            run.total = run.total.add(amount).setScale(2, java.math.RoundingMode.HALF_UP);
        }
    }

    /**
     * Records that everything up to and including {@code key} is committed. Written at once in its own transaction,
     * so it survives a crash later in the run.
     */
    public static void checkpoint(String key) {
        Run run = CURRENT.get();
        if (run != null && key != null) {
            run.lastCheckpoint = key.length() > 80 ? key.substring(0, 80) : key;
            run.checkpointWriter.accept(run);
        }
    }
}
