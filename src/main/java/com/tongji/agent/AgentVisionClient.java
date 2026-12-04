package com.tongji.agent;

import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.ai.model.SimpleApiKey;
import org.springframework.ai.model.deepseek.autoconfigure.DeepSeekChatProperties;
import org.springframework.ai.model.deepseek.autoconfigure.DeepSeekConnectionProperties;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.util.function.SingletonSupplier;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.reactive.function.client.WebClient;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

@Component
public class AgentVisionClient {

    private static final String MODEL = "deepseek-flash";
    private static final int MAX_TOKENS = 4096;

    private final Supplier<DeepSeekApi> deepSeekApi;

    @Autowired
    public AgentVisionClient(
            DeepSeekChatProperties chatProperties,
            DeepSeekConnectionProperties connectionProperties,
            ObjectProvider<RestClient.Builder> restClientBuilder,
            ObjectProvider<WebClient.Builder> webClientBuilder,
            ResponseErrorHandler responseErrorHandler) {
        this.deepSeekApi = SingletonSupplier.of(() -> createDeepSeekApi(
                Objects.requireNonNull(chatProperties),
                Objects.requireNonNull(connectionProperties),
                restClientBuilder.getIfAvailable(RestClient::builder),
                webClientBuilder.getIfAvailable(WebClient::builder),
                Objects.requireNonNull(responseErrorHandler)));
    }

    AgentVisionClient(DeepSeekApi deepSeekApi) {
        DeepSeekApi api = Objects.requireNonNull(deepSeekApi);
        this.deepSeekApi = SingletonSupplier.of(() -> api);
    }

    String complete(List<DeepSeekApi.ChatCompletionMessage> messages) {
        Objects.requireNonNull(messages, "messages");
        DeepSeekApi.ChatCompletionRequest request = new DeepSeekApi.ChatCompletionRequest(
                List.copyOf(messages), MODEL, null, MAX_TOKENS, null, null, null,
                false, null, null, null, null, null, null);

        final ResponseEntity<DeepSeekApi.ChatCompletion> response;
        try {
            response = deepSeekApi.get().chatCompletionEntity(request);
        } catch (RestClientException exception) {
            throw new VisionRequestException("DeepSeek vision request failed", exception);
        } catch (NonTransientAiException | TransientAiException exception) {
            throw new VisionRequestException("DeepSeek vision request failed", exception);
        }

        DeepSeekApi.ChatCompletion completion = response == null ? null : response.getBody();
        if (completion == null || completion.choices() == null || completion.choices().isEmpty()) {
            throw new VisionRequestException("DeepSeek vision response contained no choices");
        }

        DeepSeekApi.ChatCompletion.Choice choice = completion.choices().get(0);
        if (choice == null || choice.finishReason() == DeepSeekApi.ChatCompletionFinishReason.CONTENT_FILTER) {
            throw new VisionRequestException("DeepSeek declined the vision request");
        }
        DeepSeekApi.ChatCompletionMessage message = choice.message();
        if (message == null || !StringUtils.hasText(message.content())) {
            throw new VisionRequestException("DeepSeek vision response contained no answer");
        }
        return message.content();
    }

    private static DeepSeekApi createDeepSeekApi(
            DeepSeekChatProperties chatProperties,
            DeepSeekConnectionProperties connectionProperties,
            RestClient.Builder restClientBuilder,
            WebClient.Builder webClientBuilder,
            ResponseErrorHandler responseErrorHandler) {
        String baseUrl = StringUtils.hasText(chatProperties.getBaseUrl())
                ? chatProperties.getBaseUrl()
                : connectionProperties.getBaseUrl();
        String apiKey = StringUtils.hasText(chatProperties.getApiKey())
                ? chatProperties.getApiKey()
                : connectionProperties.getApiKey();
        if (!StringUtils.hasText(baseUrl)) {
            throw new IllegalStateException("DeepSeek base URL must be set");
        }
        if (!StringUtils.hasText(apiKey)) {
            throw new IllegalStateException("DeepSeek API key must be set");
        }

        return DeepSeekApi.builder()
                .baseUrl(baseUrl)
                .apiKey(new SimpleApiKey(apiKey))
                .completionsPath(chatProperties.getCompletionsPath())
                .betaPrefixPath(chatProperties.getBetaPrefixPath())
                .restClientBuilder(restClientBuilder)
                .webClientBuilder(webClientBuilder)
                .responseErrorHandler(responseErrorHandler)
                .build();
    }

    public static class VisionRequestException extends RuntimeException {

        public VisionRequestException(String message) {
            super(message);
        }

        public VisionRequestException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
