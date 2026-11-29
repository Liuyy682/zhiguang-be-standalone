package com.tongji.agent;

import com.tongji.auth.token.JwtService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/agent", produces = MediaType.APPLICATION_JSON_VALUE)
public class AgentController {

    private final AgentLoop agentLoop;
    private final JwtService jwtService;

    public AgentController(AgentLoop agentLoop, JwtService jwtService) {
        this.agentLoop = agentLoop;
        this.jwtService = jwtService;
    }

    @PostMapping(path = "/chat", consumes = MediaType.APPLICATION_JSON_VALUE)
    public AgentLoop.Result chat(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ChatRequest request) {
        return agentLoop.run(request.message(), jwtService.extractUserId(jwt));
    }

    public record ChatRequest(@NotBlank @Size(max = 2000) String message) {
    }
}
