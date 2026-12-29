package com.tongji.agent.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.tongji.agent.context.ContextProjector.ProjectedRequest;
import org.springframework.ai.model.deepseek.autoconfigure.DeepSeekChatProperties;
import org.springframework.ai.model.deepseek.autoconfigure.DeepSeekConnectionProperties;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.util.function.SingletonSupplier;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

/** 主循环文本和图文共用同一原生传输。 */
@Component
public class AgentVisionClient {
    static final String MODEL = "deepseek-flash";
    static final int MAX_TOKENS = 4096;

    private final Supplier<RestClient> client;
    private final String path;

    @Autowired
    public AgentVisionClient(DeepSeekChatProperties chat, DeepSeekConnectionProperties connection,
                             ObjectProvider<RestClient.Builder> builders, ResponseErrorHandler errors) {
        path = chat.getCompletionsPath();
        client = SingletonSupplier.of(() -> {
            String url = StringUtils.hasText(chat.getBaseUrl()) ? chat.getBaseUrl() : connection.getBaseUrl();
            String key = StringUtils.hasText(chat.getApiKey()) ? chat.getApiKey() : connection.getApiKey();
            if (!StringUtils.hasText(path)) throw new IllegalStateException("DeepSeek 请求路径未配置");
            if (!StringUtils.hasText(url) || !StringUtils.hasText(key)) {
                throw new IllegalStateException("DeepSeek 服务地址或密钥未配置");
            }
            return builders.getIfAvailable(RestClient::builder).baseUrl(url)
                    .defaultHeaders(headers -> headers.setBearerAuth(key)).defaultStatusHandler(errors).build();
        });
    }

    AgentVisionClient(RestClient client, String path) {
        this.client = () -> client;
        this.path = path;
    }

    JsonNode call(ProjectedRequest request) {
        var body = request.input().objectNode().put("model", MODEL).put("max_tokens", MAX_TOKENS).put("stream", false);
        body.putObject("thinking").put("type", "disabled");
        body.setAll(request.input());
        try {
            return client.get().post().uri(path).contentType(MediaType.APPLICATION_JSON)
                    .body(body.toString().getBytes(StandardCharsets.UTF_8)).retrieve().body(JsonNode.class);
        } catch (RestClientException | NonTransientAiException | TransientAiException failure) {
            if (request.hasImages()) throw new VisionRequestException();
            throw new IllegalStateException("DeepSeek 请求失败");
        }
    }

    static class VisionRequestException extends RuntimeException {}
}
