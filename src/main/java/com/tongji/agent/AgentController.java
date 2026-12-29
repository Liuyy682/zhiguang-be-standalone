package com.tongji.agent;

import com.tongji.agent.conversation.ConversationBusyException;
import com.tongji.agent.conversation.ConversationNotFoundException;
import com.tongji.agent.context.ContextBudgetExceededException;
import com.tongji.auth.token.JwtService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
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
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping(path = "/api/v1/agent", produces = MediaType.APPLICATION_JSON_VALUE)
public class AgentController {
    private static final int MAX_MESSAGE_LENGTH = 2000;
    public static final String UUID_FORMAT = "[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}";
    private static final java.util.regex.Pattern RUN_ID_PATTERN = java.util.regex.Pattern.compile(UUID_FORMAT);

    private final AgentLoop agentLoop;
    private final JwtService jwtService;
    private final AgentRunRegistry runRegistry;
    private final AgentRunService runs;

    public AgentController(AgentLoop agentLoop, JwtService jwtService, AgentRunRegistry runRegistry,
                           AgentRunService runs) {
        this.runs = runs;
        this.agentLoop = agentLoop;
        this.jwtService = jwtService;
        this.runRegistry = runRegistry;
    }

    @PostMapping(path = "/chat", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> chat(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ChatRequest request) {
        long userId = jwtService.extractUserId(jwt);
        UUID conversation = request.id();
        if (request.runId() == null) {
            if (conversation != null) {
                var result = agentLoop.runSync(AgentLoop.SyncRunRequest.builder(request.message(), userId)
                        .conversationId(conversation)
                        .newTopic(request.shift()).build());
                return ResponseEntity.ok(new ChatResponse(result.status(), result.answer(), conversation));
            }
            return ResponseEntity.ok(agentLoop.runSync(AgentLoop.SyncRunRequest.builder(request.message(), userId).build()));
        }

        UUID runId = UUID.fromString(request.runId());
        var activeRun = runRegistry.open(userId, runId);
        if (activeRun.isEmpty()) {
            return runConflict();
        }

        AgentRunRegistry.Run run = activeRun.get();
        try {
            var sync = AgentLoop.SyncRunRequest.builder(request.message(), userId).activeRun(run);
            if (conversation != null) sync.conversationId(conversation).newTopic(request.shift());
            AgentLoop.Result result = agentLoop.runSync(sync.build());
            return ResponseEntity.ok(new TrackedChatResponse(result.status(), result.answer(), runId, run.finish(), conversation));
        } finally {
            run.finish();
        }
    }

    @PostMapping(path = "/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AgentRunService.Submission> submit(@AuthenticationPrincipal Jwt jwt,
                                                            @Valid @RequestBody ChatRequest request) {
        UUID id = request.runId() == null ? UUID.randomUUID() : UUID.fromString(request.runId());
        long user = jwtService.extractUserId(jwt);
        UUID conversation = request.id();
        return ResponseEntity.accepted().body(conversation == null ? runs.submit(user, id, request.message())
                : runs.submit(user, id, request.message(), conversation, request.shift()));
    }

    @GetMapping("/runs/{runId}")
    public ResponseEntity<?> get(@AuthenticationPrincipal Jwt jwt, @PathVariable String runId) {
        if (!RUN_ID_PATTERN.matcher(runId).matches()) {
            return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "runId 必须为 UUID");
        }
        var snapshot = runs.get(jwtService.extractUserId(jwt), UUID.fromString(runId));
        if (snapshot.isEmpty()) {
            return error(HttpStatus.NOT_FOUND, "AGENT_RUN_NOT_FOUND", "未找到 Agent 运行");
        }
        return ResponseEntity.ok(snapshot.get());
    }

    @PostMapping(path = "/runs/{runId}/guidance", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> submitGuidance(@AuthenticationPrincipal Jwt jwt, @PathVariable String runId,
                                            @Valid @RequestBody GuidanceRequest request) {
        if (!RUN_ID_PATTERN.matcher(runId).matches()) {
            return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "runId 必须为 UUID");
        }

        return switch (runs.guide(jwtService.extractUserId(jwt), UUID.fromString(runId),
                UUID.fromString(request.messageId()), request.message())) {
            case ACCEPTED -> ResponseEntity.accepted().build();
            case NOT_FOUND -> error(HttpStatus.NOT_FOUND, "AGENT_RUN_NOT_FOUND", "未找到活动的 Agent 运行");
            case CONFLICT -> error(HttpStatus.CONFLICT, "AGENT_GUIDANCE_CONFLICT", "该 messageId 已用于其他消息");
            case LIMIT_REACHED -> error(HttpStatus.TOO_MANY_REQUESTS, "AGENT_GUIDANCE_LIMIT_REACHED", "本次运行的补充消息已达上限");
        };
    }

    @ExceptionHandler(ContextBudgetExceededException.class)
    public ResponseEntity<?> budgetExceeded() {
        return error(HttpStatus.UNPROCESSABLE_ENTITY, "AGENT_CONTEXT_BUDGET_EXCEEDED",
                "当前上下文超出预算限制，请精简问题或缩小查询范围后重试");
    }

    @ExceptionHandler(AgentLoop.RunAlreadyExistsException.class)
    public ResponseEntity<?> runConflict() {
        return error(HttpStatus.CONFLICT, "AGENT_RUN_CONFLICT", "该 Agent 运行已启动");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<?> unreadableRequest() {
        return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "请求体格式不正确");
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of("code", code, "message", message));
    }

    public record ChatRequest(@NotBlank @Size(max = MAX_MESSAGE_LENGTH) String message,
                              @Pattern(regexp = UUID_FORMAT, message = "runId 必须为 UUID") String runId,
                              @Pattern(regexp = UUID_FORMAT) String conversationId, Boolean newTopic) {
        public ChatRequest(String message, String runId) { this(message, runId, null, false); }
        boolean shift() { return Boolean.TRUE.equals(newTopic); }
        UUID id() {
            if (conversationId == null && shift()) throw new InvalidTopic();
            return conversationId == null ? null : UUID.fromString(conversationId);
        }
    }

    private static class InvalidTopic extends RuntimeException {}

    @ExceptionHandler(InvalidTopic.class)
    public ResponseEntity<?> topicError() {
        return error(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "newTopic 仅在指定 conversationId 时有效");
    }

    @ExceptionHandler(ConversationBusyException.class)
    public ResponseEntity<?> busy() {
        return error(HttpStatus.CONFLICT, "AGENT_CONVERSATION_BUSY", "会话已有未结束的运行");
    }

    @ExceptionHandler(ConversationNotFoundException.class)
    public ResponseEntity<?> missing() {
        return error(HttpStatus.NOT_FOUND, "AGENT_CONVERSATION_NOT_FOUND", "未找到会话");
    }

    private record ChatResponse(String status, String answer, UUID conversationId) {}

    public record GuidanceRequest(@NotBlank @Pattern(regexp = UUID_FORMAT, message = "messageId 必须为 UUID")
                                  String messageId, @NotBlank @Size(max = MAX_MESSAGE_LENGTH) String message) {
    }

    private record TrackedChatResponse(String status, String answer, UUID runId, List<UUID> unappliedGuidanceIds,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            UUID conversationId) {
    }
}
