package com.tongji.agent.approval;

import com.tongji.agent.AgentRunRepository;
import com.tongji.agent.AgentRunState;
import com.tongji.agent.ReportDeadline;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentRunRepository.ApprovalDecision;
import com.tongji.agent.AgentRunRepository.ApprovalResolution;
import com.tongji.agent.AgentRunRepository.ApprovalStatus;
import com.tongji.agent.AgentRunRepository.ApprovalView;
import com.tongji.agent.tool.ToolInvocationContext;
import com.tongji.agent.tool.ToolRegistry;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class AgentApprovalService {
    private static final int MAX_REASON_LENGTH = 500;

    private final AgentRunRepository repository;
    private final ToolRegistry tools;

    public AgentApprovalService(AgentRunRepository repository, ToolRegistry tools) {
        this.repository = repository;
        this.tools = tools;
    }

    public List<ApprovalView> list(long userId, ApprovalStatus status, int limit) {
        if (limit < 1 || limit > 50) {
            throw new IllegalArgumentException("limit 必须在 1 到 50 之间");
        }
        return repository.listApprovals(userId, status, limit);
    }

    public Optional<ApprovalView> get(long userId, UUID runId, UUID approvalId) {
        return repository.getApproval(userId, runId, approvalId);
    }

    public ApprovalResolution decide(long userId, UUID runId, UUID approvalId,
                                     ApprovalDecision decision, String reason,
                                     ObjectNode modifiedArguments) {
        if (decision == null) {
            throw new IllegalArgumentException("decision 不能为空");
        }
        if (decision == ApprovalDecision.REJECT && modifiedArguments != null) {
            throw new IllegalArgumentException("拒绝审批时不能指定 modifiedArguments");
        }
        String normalizedReason = normalizeReason(reason);
        ToolInvocationContext context = ToolInvocationContext.builder(userId, true)
                .mode(AgentRunState.Mode.ASYNC)
                .deadline(ReportDeadline.unlimited())
                .runId(runId).build();
        return repository.resolveApproval(
                userId, runId, approvalId, decision, normalizedReason, modifiedArguments,
                (toolName, originalArgs, modifiedArgs) ->
                        tools.executeApproved(toolName, originalArgs, modifiedArgs, context),
                toolName -> tools.rejectedApprovalObservation(toolName, normalizedReason),
                tools::expiredApprovalObservation);
    }

    private static String normalizeReason(String reason) {
        if (reason == null) return null;
        String trimmed = reason.strip();
        if (trimmed.isEmpty()) return null;
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException("审批备注不能超过 " + MAX_REASON_LENGTH + " 个字符");
        }
        return trimmed;
    }
}
