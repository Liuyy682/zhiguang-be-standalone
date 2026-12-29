package com.tongji.agent.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.agent.ReportDeadline;
import com.tongji.agent.context.ContextProjector.ProjectedRequest;
import org.springframework.ai.deepseek.api.DeepSeekApi.ChatCompletionMessage;
import org.springframework.web.client.RestClient;

import java.util.List;

public final class ModelTestAccess {
    private ModelTestAccess() {}

    public static String complete(AgentReportClient client, List<ChatCompletionMessage> messages, ReportDeadline deadline) {
        return client.complete(messages, deadline);
    }

    public static AgentVisionClient client(RestClient transport, String path) {
        return new AgentVisionClient(transport, path);
    }

    public static JsonNode call(AgentVisionClient client, ProjectedRequest request) {
        return client.call(request);
    }
}
