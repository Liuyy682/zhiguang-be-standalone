package com.tongji.agent;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/** 用单调时钟消耗数据库返回的剩余时间，避免依赖应用与数据库的时钟同步。 */
public final class ReportDeadline {
    private static final ReportDeadline UNLIMITED = new ReportDeadline(0);
    private final long deadlineNanos;

    private ReportDeadline(long deadlineNanos) {
        this.deadlineNanos = deadlineNanos;
    }

    public static ReportDeadline unlimited() {
        return UNLIMITED;
    }

    static ReportDeadline fromDatabase(long queryStart, long remainingMicros) {
        return new ReportDeadline(queryStart + TimeUnit.MICROSECONDS.toNanos(remainingMicros));
    }

    public Duration limit(Duration requestTimeout) {
        if (this == UNLIMITED) return requestTimeout;
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) throw new ExpiredException();
        return Duration.ofNanos(Math.min(remaining, requestTimeout.toNanos()));
    }

    static final class ExpiredException extends RuntimeException {}
}
