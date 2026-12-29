package com.tongji.agent.security;

import java.util.Collection;
import java.util.Set;

public interface AgentCommentAccessChecker {
    Set<Long> existingCommentIds(long postId, Collection<Long> commentIds);
}
