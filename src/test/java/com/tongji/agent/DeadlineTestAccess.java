package com.tongji.agent;

public final class DeadlineTestAccess {
    private DeadlineTestAccess() {}

    public static ReportDeadline fromDatabase(long queryStart, long remainingMicros) {
        return ReportDeadline.fromDatabase(queryStart, remainingMicros);
    }

    public static Class<? extends RuntimeException> expiredException() {
        return ReportDeadline.ExpiredException.class;
    }
}
