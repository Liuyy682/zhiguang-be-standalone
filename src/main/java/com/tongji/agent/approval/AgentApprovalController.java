package com.tongji.agent.approval;

import com.tongji.agent.AgentController;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentRunRepository.ApprovalDecision;
import com.tongji.agent.AgentRunRepository.ApprovalResolution;
import com.tongji.agent.AgentRunRepository.ApprovalStatus;
import com.tongji.agent.AgentRunRepository.ApprovalView;
import com.tongji.agent.tool.ToolRegistry;
import com.tongji.auth.token.JwtService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping(path = "/api/v1/agent", produces = MediaType.APPLICATION_JSON_VALUE)
public class AgentApprovalController {
    private final AgentApprovalService approvals;
    private final JwtService jwtService;

    public AgentApprovalController(AgentApprovalService approvals, JwtService jwtService) {
        this.approvals = approvals;
        this.jwtService = jwtService;
    }

    @GetMapping("/approvals")
    public ResponseEntity<?> list(@AuthenticationPrincipal Jwt jwt,
                                  @RequestParam(required = false) String status,
                                  @RequestParam(defaultValue = "20") int limit) {
        if (limit < 1 || limit > 50) {
            return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "limit 必须在 1 到 50 之间");
        }
        ApprovalStatus parsedStatus = null;
        if (status != null) {
            try {
                parsedStatus = ApprovalStatus.valueOf(status.toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "status 取值无效");
            }
        }
        List<ApprovalView> items = approvals.list(jwtService.extractUserId(jwt), parsedStatus, limit);
        return ResponseEntity.ok(items);
    }

    @GetMapping("/runs/{runId}/approvals/{approvalId}")
    public ResponseEntity<?> get(@AuthenticationPrincipal Jwt jwt,
                                 @PathVariable String runId,
                                 @PathVariable String approvalId) {
        if (!runId.matches(AgentController.UUID_FORMAT) || !approvalId.matches(AgentController.UUID_FORMAT)) {
            return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "runId 和 approvalId 必须为 UUID");
        }
        return approvals.get(jwtService.extractUserId(jwt), UUID.fromString(runId), UUID.fromString(approvalId))
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> error(HttpStatus.NOT_FOUND, "AGENT_APPROVAL_NOT_FOUND", "未找到审批单"));
    }

    @PostMapping(path = "/runs/{runId}/approvals/{approvalId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> decide(@AuthenticationPrincipal Jwt jwt,
                                    @PathVariable String runId,
                                    @PathVariable String approvalId,
                                    @RequestBody JsonNode body) {
        if (!runId.matches(AgentController.UUID_FORMAT) || !approvalId.matches(AgentController.UUID_FORMAT)) {
            return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "runId 和 approvalId 必须为 UUID");
        }
        if (body == null || !body.isObject() || !body.has("decision") || !body.get("decision").isTextual()) {
            return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "decision 必须为 APPROVE 或 REJECT");
        }
        ApprovalDecision decision;
        try {
            decision = ApprovalDecision.valueOf(body.get("decision").textValue().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "decision 必须为 APPROVE 或 REJECT");
        }
        String reason = null;
        if (body.has("reason") && !body.get("reason").isNull()) {
            if (!body.get("reason").isTextual()) {
                return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "reason 必须为字符串");
            }
            reason = body.get("reason").textValue();
        }
        ObjectNode modifiedArguments = null;
        if (body.has("modifiedArguments") && !body.get("modifiedArguments").isNull()) {
            if (!(body.get("modifiedArguments") instanceof ObjectNode obj)) {
                return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "modifiedArguments 必须为 JSON 对象");
            }
            modifiedArguments = obj;
        }
        ApprovalResolution resolution = approvals.decide(
                jwtService.extractUserId(jwt), UUID.fromString(runId), UUID.fromString(approvalId),
                decision, reason, modifiedArguments);
        return switch (resolution.outcome()) {
            case RESOLVED -> ResponseEntity.ok(resolution.approval());
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "AGENT_APPROVAL_NOT_FOUND", "未找到审批单");
            case ALREADY_DECIDED -> error(HttpStatus.CONFLICT, "AGENT_APPROVAL_ALREADY_DECIDED", "该审批单已处理");
            case EXPIRED -> error(HttpStatus.CONFLICT, "AGENT_APPROVAL_EXPIRED", "该审批单已超时失效");
        };
    }

    @ExceptionHandler({ToolRegistry.InvalidApprovalArgumentsException.class, IllegalArgumentException.class})
    public ResponseEntity<?> badRequest(IllegalArgumentException ex) {
        String message = ex.getMessage() == null || ex.getMessage().isBlank() ? "请求参数不正确" : ex.getMessage();
        return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", message);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> unreadableRequest() {
        return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "请求体格式不正确");
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of("code", code, "message", message));
    }
}
