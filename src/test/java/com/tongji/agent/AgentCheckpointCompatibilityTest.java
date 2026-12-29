package com.tongji.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tongji.agent.model.AgentModel;
import com.tongji.agent.security.AccessScope;
import com.tongji.agent.security.ReferencedResource;
import com.tongji.agent.tool.PostImagesTool;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AgentCheckpointCompatibilityTest {
    // 由迁包前的 AgentCheckpoint 和 ObjectMapper 写出，保留无 callId 的历史调用。
    private static final String HISTORY = """
            {"traceId":"00000000-0000-0000-0000-000000000123","history":[
              {"type":"tool_exchange","toolCall":{"callId":"call_01","name":"get_post_images","arguments":{"postId":"17"}},
               "observation":{"data":{"tool":"get_post_images","postId":"17"},
                 "images":[{"index":1,"url":"https://img.test/1"}],"terminalAnswer":null,"authorizationRejected":false,
                 "references":[{"postId":17,"scope":"PUBLIC_POST","commentId":19}]}},
              {"type":"user_guidance","message":"继续"},
              {"type":"tool_exchange","toolCall":{"name":"read_history","arguments":{}},
               "observation":{"data":{"status":"unavailable"},"images":[],"terminalAnswer":null,
                 "authorizationRejected":true,"references":[]}}],
             "pendingToolCall":null,"activatedSkills":[],"businessToolCallCount":null,"skillLoadCount":null,
             "allowedTools":null,"conversationAnchor":null,
             "referencedResources":[{"postId":17,"scope":"PUBLIC_POST","commentId":19}],
             "feedbackReportMeta":null,"memorySnapshot":null}
            """;

    @Test
    void readsAndRewritesPreMigrationCheckpoint() throws Exception {
        var mapper = new ObjectMapper();
        var checkpoint = mapper.readValue(HISTORY, AgentCheckpoint.class);
        var history = checkpoint.history();
        var first = ((AgentModel.ToolExchange) history.getFirst()).observation();
        assertThat(first.images()).containsExactly(new PostImagesTool.Image(1, "https://img.test/1"));
        assertThat(first.references()).containsExactly(new ReferencedResource(17, AccessScope.PUBLIC_POST, 19L));
        assertThat(history.get(1)).isEqualTo(new AgentModel.UserGuidance("继续"));
        assertThat(((AgentModel.ToolExchange) history.getLast()).observation().authorizationRejected()).isTrue();
        assertThat(mapper.readTree(mapper.writeValueAsString(checkpoint))).isEqualTo(mapper.readTree(HISTORY));
    }
}
