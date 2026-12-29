package com.tongji.agent.memory;

import com.tongji.agent.AgentController;
import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.auth.token.JwtService;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/v1/agent/memories")
public class AgentMemoryController {
    private final AgentMemoryService service;
    private final JwtService jwt;

    public AgentMemoryController(AgentMemoryService service, JwtService jwt) {
        this.service = service;
        this.jwt = jwt;
    }

    @ExceptionHandler(AgentMemoryService.Problem.class)
    ResponseEntity<?> problem(AgentMemoryService.Problem problem) {
        return ResponseEntity.status(problem.getMessage().equals("AGENT_MEMORY_NOT_FOUND") ? 404 : 409)
                .body(Map.of("code", problem.getMessage()));
    }

    @ExceptionHandler({IllegalArgumentException.class, org.springframework.http.converter.HttpMessageNotReadableException.class})
    ResponseEntity<?> invalid() { return ResponseEntity.badRequest().body(Map.of("code","BAD_REQUEST")); }

    private UUID id(String value) {
        if (!value.matches(AgentController.UUID_FORMAT)) throw new IllegalArgumentException();
        return UUID.fromString(value);
    }

    private String text(JsonNode body, String field) {
        if (!body.has(field)) return null;
        if (!body.get(field).isTextual()) throw new IllegalArgumentException();
        return body.get(field).textValue();
    }

    @GetMapping
    public AgentMemoryService.Listing list(@AuthenticationPrincipal Jwt token,
            @RequestParam(required=false) String status, @RequestParam(required=false) String category) {
        return service.list(jwt.extractUserId(token), status == null ? null : MemoryStatus.valueOf(status),
                category == null ? null : MemoryCategory.valueOf(category));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public AgentMemoryService.Item create(@AuthenticationPrincipal Jwt token, @RequestBody JsonNode body) {
        if (!body.has("category")) throw new IllegalArgumentException();
        return service.create(jwt.extractUserId(token), MemoryCategory.valueOf(text(body,"category")), text(body,"content"));
    }

    @PatchMapping("/{memoryId}")
    public AgentMemoryService.Item patch(@AuthenticationPrincipal Jwt token, @PathVariable String memoryId,
                                         @RequestBody JsonNode body) {
        var version = body.get("expectedVersion");
        if (version != null && (!version.isIntegralNumber() || !version.canConvertToInt()))
            throw new IllegalArgumentException();
        return service.patch(jwt.extractUserId(token), id(memoryId),
                body.has("category") ? MemoryCategory.valueOf(text(body,"category")) : null,
                text(body,"content"), body.has("status") ? MemoryStatus.valueOf(text(body,"status")) : null,
                version == null ? null : version.intValue());
    }

    @DeleteMapping("/{memoryId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal Jwt token, @PathVariable String memoryId) {
        service.delete(jwt.extractUserId(token), id(memoryId));
    }

    @GetMapping("/settings")
    public AgentMemoryService.Settings settings(@AuthenticationPrincipal Jwt token) {
        return service.settings(jwt.extractUserId(token));
    }

    @PutMapping("/settings")
    public AgentMemoryService.Settings configure(@AuthenticationPrincipal Jwt token, @RequestBody JsonNode body) {
        if (!body.path("enabled").isBoolean()) throw new IllegalArgumentException();
        return service.configure(jwt.extractUserId(token), body.get("enabled").booleanValue());
    }
}
