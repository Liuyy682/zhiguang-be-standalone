package com.tongji.agent.model;

import com.tongji.agent.AgentTaskProperties;
import com.tongji.agent.ReportDeadline;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.ai.model.deepseek.autoconfigure.DeepSeekChatProperties;
import org.springframework.ai.model.deepseek.autoconfigure.DeepSeekConnectionProperties;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 反馈报告独立限制完整响应的等待时间，不改变普通 Agent 和其他模型调用的配置。 */
@Component
public class AgentReportClient {

    private static final Logger log = LoggerFactory.getLogger(AgentReportClient.class);
    private final HttpClient httpClient;
    private final DeepSeekChatProperties chatProperties;
    private final DeepSeekConnectionProperties connectionProperties;
    private final AgentTaskProperties properties;
    private final ObjectMapper objectMapper;

    public AgentReportClient(
            DeepSeekChatProperties chatProperties,
            DeepSeekConnectionProperties connectionProperties,
            AgentTaskProperties properties,
            ObjectMapper objectMapper) {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(properties.reportConnectTimeoutSeconds()))
                .build();
        this.chatProperties = chatProperties;
        this.connectionProperties = connectionProperties;
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    String complete(List<DeepSeekApi.ChatCompletionMessage> messages, ReportDeadline deadline) {
        return completeWithin(messages, deadline.limit(Duration.ofSeconds(properties.reportRequestTimeoutSeconds())));
    }

    public String completeWithin(List<DeepSeekApi.ChatCompletionMessage> messages, Duration remaining) {
        DeepSeekApi.ChatCompletionRequest payload = new DeepSeekApi.ChatCompletionRequest(
                List.copyOf(messages), AgentVisionClient.MODEL, null, AgentVisionClient.MAX_TOKENS, null, null, null,
                false, null, null, null, null, null, null);
        final byte[] body;
        try {
            body = objectMapper.writeValueAsBytes(payload);
        } catch (IOException exception) {
            throw new RestClientException("Could not serialize DeepSeek feedback report request", exception);
        }

        HttpRequest request = HttpRequest.newBuilder(endpoint())
                .timeout(remaining)
                .header("Authorization", "Bearer " + apiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        CompletableFuture<HttpResponse<byte[]>> responseFuture = httpClient.sendAsync(
                request, HttpResponse.BodyHandlers.ofByteArray());
        // 等到响应体读取完毕，超时后同时取消底层请求。
        final HttpResponse<byte[]> response;
        try {
            response = responseFuture.get(remaining.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException exception) {
            responseFuture.cancel(true);
            log.warn("反馈报告模型请求超时");
            throw new RestClientException("DeepSeek feedback report request timed out", exception);
        } catch (InterruptedException exception) {
            responseFuture.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("反馈报告请求被中断", exception);
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof java.net.http.HttpTimeoutException) {
                log.warn("反馈报告模型请求超时");
            }
            throw new RestClientException("DeepSeek feedback report request failed", exception.getCause());
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RestClientException("DeepSeek feedback report request returned HTTP " + response.statusCode());
        }
        try {
            DeepSeekApi.ChatCompletion completion = objectMapper.readValue(response.body(), DeepSeekApi.ChatCompletion.class);
            if (completion == null || completion.choices() == null || completion.choices().isEmpty()) {
                throw new RestClientException("DeepSeek feedback report response contained no choices");
            }
            DeepSeekApi.ChatCompletion.Choice choice = completion.choices().get(0);
            if (choice == null || choice.finishReason() == DeepSeekApi.ChatCompletionFinishReason.CONTENT_FILTER) {
                throw new RestClientException("DeepSeek declined the feedback report request");
            }
            DeepSeekApi.ChatCompletionMessage answer = choice.message();
            if (answer == null || !StringUtils.hasText(answer.content())) {
                throw new RestClientException("DeepSeek feedback report response contained no answer");
            }
            return answer.content();
        } catch (IOException exception) {
            throw new RestClientException("Could not read DeepSeek feedback report response", exception);
        }
    }

    private URI endpoint() {
        String baseUrl = StringUtils.hasText(chatProperties.getBaseUrl())
                ? chatProperties.getBaseUrl() : connectionProperties.getBaseUrl();
        String path = chatProperties.getCompletionsPath();
        if (!StringUtils.hasText(baseUrl)) {
            throw new IllegalStateException("DeepSeek base URL must be set");
        }
        if (!StringUtils.hasText(path)) {
            throw new IllegalStateException("DeepSeek completions path must be set");
        }
        return URI.create(baseUrl.replaceAll("/+$", "") + "/" + path.replaceAll("^/+", ""));
    }

    private String apiKey() {
        String apiKey = StringUtils.hasText(chatProperties.getApiKey())
                ? chatProperties.getApiKey() : connectionProperties.getApiKey();
        if (!StringUtils.hasText(apiKey)) {
            throw new IllegalStateException("DeepSeek API key must be set");
        }
        return apiKey;
    }
}
