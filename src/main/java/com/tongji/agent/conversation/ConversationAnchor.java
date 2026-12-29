package com.tongji.agent.conversation;

public record ConversationAnchor(long anchorSeq, long topicBoundarySeq, Long summaryId, boolean topicShifted) {}
