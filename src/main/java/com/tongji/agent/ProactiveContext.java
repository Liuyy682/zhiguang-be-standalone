package com.tongji.agent;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.UUID;

public record ProactiveContext(UUID ticketId, Long postId,
                               @JsonInclude(JsonInclude.Include.NON_NULL) String progressSummary) {
    public ProactiveContext {
        if (ticketId == null || postId == null || postId <= 0) throw new IllegalArgumentException("工单或帖子无效");
        if (progressSummary != null && progressSummary.isBlank()) progressSummary = null;
        if (progressSummary != null && progressSummary.length() > 2000) throw new IllegalArgumentException("进度摘要过长");
    }
}
