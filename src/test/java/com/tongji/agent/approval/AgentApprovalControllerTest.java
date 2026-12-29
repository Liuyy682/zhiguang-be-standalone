package com.tongji.agent.approval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tongji.agent.AgentRunRepository.ApprovalDecision;
import com.tongji.agent.AgentRunRepository.ApprovalResolution;
import com.tongji.agent.AgentRunRepository.ApprovalResolutionOutcome;
import com.tongji.agent.AgentRunRepository.ApprovalStatus;
import com.tongji.agent.AgentRunRepository.ApprovalView;
import com.tongji.agent.tool.ToolRegistry;
import com.tongji.auth.config.AuthProperties;
import com.tongji.auth.config.SecurityConfig;
import com.tongji.auth.token.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = AgentApprovalController.class)
@Import({SecurityConfig.class, JwtService.class})
class AgentApprovalControllerTest {
    private static final long USER_ID = 1001L;
    private static final UUID RUN_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID APPROVAL_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ObjectMapper mapper;
    @MockBean
    private AgentApprovalService approvals;
    @MockBean
    private JwtDecoder jwtDecoder;
    @MockBean
    private JwtEncoder jwtEncoder;
    @MockBean
    private AuthProperties authProperties;

    private ApprovalView sample(String status) {
        ObjectNode args = mapper.createObjectNode().put("title", "草稿标题");
        ObjectNode preview = mapper.createObjectNode().put("action", "create_post_draft");
        return new ApprovalView(APPROVAL_ID, RUN_ID, null, "create_post_draft", status, args,
                null, preview, null, null, null, Instant.now().plusSeconds(600), null, Instant.now());
    }

    @Test
    void listsGetsAndDecidesApprovals() throws Exception {
        when(approvals.list(USER_ID, ApprovalStatus.PENDING, 10)).thenReturn(List.of(sample("pending")));
        mvc.perform(get("/api/v1/agent/approvals?status=PENDING&limit=10")
                        .with(jwt().jwt(t -> t.claim("uid", USER_ID))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].approvalId").value(APPROVAL_ID.toString()))
                .andExpect(jsonPath("$[0].status").value("pending"));

        when(approvals.get(USER_ID, RUN_ID, APPROVAL_ID)).thenReturn(Optional.of(sample("pending")));
        mvc.perform(get("/api/v1/agent/runs/" + RUN_ID + "/approvals/" + APPROVAL_ID)
                        .with(jwt().jwt(t -> t.claim("uid", USER_ID))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.toolName").value("create_post_draft"));

        when(approvals.decide(eq(USER_ID), eq(RUN_ID), eq(APPROVAL_ID), eq(ApprovalDecision.APPROVE), eq("可以"), any()))
                .thenReturn(new ApprovalResolution(ApprovalResolutionOutcome.RESOLVED, sample("executed")));
        mvc.perform(post("/api/v1/agent/runs/" + RUN_ID + "/approvals/" + APPROVAL_ID)
                        .with(jwt().jwt(t -> t.claim("uid", USER_ID)))
                        .contentType(APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVE\",\"reason\":\"可以\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("executed"));
    }

    @Test
    void mapsErrorStatusesProperly() throws Exception {
        mvc.perform(get("/api/v1/agent/approvals?status=INVALID")
                        .with(jwt().jwt(t -> t.claim("uid", USER_ID))))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/v1/agent/runs/not-uuid/approvals/" + APPROVAL_ID)
                        .with(jwt().jwt(t -> t.claim("uid", USER_ID))))
                .andExpect(status().isBadRequest());

        when(approvals.get(USER_ID, RUN_ID, APPROVAL_ID)).thenReturn(Optional.empty());
        mvc.perform(get("/api/v1/agent/runs/" + RUN_ID + "/approvals/" + APPROVAL_ID)
                        .with(jwt().jwt(t -> t.claim("uid", USER_ID))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("AGENT_APPROVAL_NOT_FOUND"));

        when(approvals.decide(eq(USER_ID), eq(RUN_ID), eq(APPROVAL_ID), eq(ApprovalDecision.REJECT), any(), any()))
                .thenReturn(new ApprovalResolution(ApprovalResolutionOutcome.ALREADY_DECIDED, sample("executed")));
        mvc.perform(post("/api/v1/agent/runs/" + RUN_ID + "/approvals/" + APPROVAL_ID)
                        .with(jwt().jwt(t -> t.claim("uid", USER_ID)))
                        .contentType(APPLICATION_JSON)
                        .content("{\"decision\":\"REJECT\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("AGENT_APPROVAL_ALREADY_DECIDED"));

        when(approvals.decide(eq(USER_ID), eq(RUN_ID), eq(APPROVAL_ID), eq(ApprovalDecision.APPROVE), any(), any()))
                .thenReturn(new ApprovalResolution(ApprovalResolutionOutcome.EXPIRED, sample("expired")));
        mvc.perform(post("/api/v1/agent/runs/" + RUN_ID + "/approvals/" + APPROVAL_ID)
                        .with(jwt().jwt(t -> t.claim("uid", USER_ID)))
                        .contentType(APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVE\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("AGENT_APPROVAL_EXPIRED"));

        when(approvals.decide(eq(USER_ID), eq(RUN_ID), eq(APPROVAL_ID), eq(ApprovalDecision.APPROVE), any(), any()))
                .thenThrow(new ToolRegistry.InvalidApprovalArgumentsException("不允许修改受保护的目标参数"));
        mvc.perform(post("/api/v1/agent/runs/" + RUN_ID + "/approvals/" + APPROVAL_ID)
                        .with(jwt().jwt(t -> t.claim("uid", USER_ID)))
                        .contentType(APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVE\",\"modifiedArguments\":{\"postId\":\"999\",\"title\":\"x\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }
}
