package com.tongji.agent;

public record ConversationAnchor(long anchorSeq, long topicBoundarySeq, Long summaryId, boolean topicShifted) {}
