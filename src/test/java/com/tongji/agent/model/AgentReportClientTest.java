package com.tongji.agent.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.tongji.agent.AgentTaskProperties;
import com.tongji.agent.DeadlineTestAccess;
import com.tongji.agent.ReportDeadline;
import com.tongji.agent.conversation.AgentConversationProperties;
import com.tongji.agent.conversation.AgentSummaryClient;
import com.tongji.agent.conversation.SummaryTestAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.deepseek.api.DeepSeekApi;
import org.springframework.ai.model.deepseek.autoconfigure.DeepSeekChatProperties;
import org.springframework.ai.model.deepseek.autoconfigure.DeepSeekConnectionProperties;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpConnectTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class AgentReportClientTest {

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void summaryUsesIndependentTimeout() throws Exception {
        var release = new CountDownLatch(1);
        server = server(exchange -> {
            try (exchange) {
                release.await(6, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        var config = new AgentConversationProperties(3,4,5000,60,3,30,1,20,24576,8192);
        var summary = new AgentSummaryClient(client(Duration.ofSeconds(10)),config);
        try {
            var failure = assertThrows(RestClientException.class, () -> SummaryTestAccess.complete(summary, "{}"));
            assertTrue(failure.getCause() instanceof java.util.concurrent.TimeoutException
                    || failure.getCause() instanceof java.net.http.HttpTimeoutException);
        } finally {
            release.countDown();
        }
    }

    @Test
    void connectionTimeoutBoundsStalledTlsHandshake() throws Exception {
        // 只监听 TCP 端口，不响应 TLS 握手。连接超时应先于 10 秒请求超时。
        try (var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            var client = client("https://127.0.0.1:" + socket.getLocalPort(), 10);
            var failure = assertThrows(RestClientException.class,
                    () -> client.complete(messages(), ReportDeadline.unlimited()));
            assertTrue(failure.getCause() instanceof HttpConnectTimeoutException);
        }
    }

    @Test
    void stalledVisionConsumesRemainingBudgetAndPreventsTextFallback() throws Exception {
        var requests = new AtomicInteger();
        var release = new CountDownLatch(1);
        server = server(exchange -> {
            requests.incrementAndGet();
            try (exchange) {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        var completion = new AgentCompletionClient(mock(AgentVisionClient.class),
                client(Duration.ofSeconds(10)));
        try {
            var deadline = DeadlineTestAccess.fromDatabase(System.nanoTime(), 800_000);
            assertThrows(DeadlineTestAccess.expiredException(), () -> completion.completeFeedbackReport(
                    "生成反馈报告", List.of(new com.tongji.agent.tool.PostImagesTool.Image(1, "https://image.test/a.jpg")),
                    deadline));
            assertEquals(1, requests.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void cancelsRequestWhenResponseBodyExceedsBudget() throws Exception {
        CountDownLatch clientDisconnected = new CountDownLatch(1);
        server = server(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                while (true) {
                    output.write("x".getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    Thread.sleep(20);
                }
            } catch (IOException exception) {
                clientDisconnected.countDown();
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
        AgentReportClient client = client(Duration.ofSeconds(1));

        long startedAt = System.nanoTime();
        assertThrows(RestClientException.class, () -> client.complete(messages(), ReportDeadline.unlimited()));
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

        assertTrue(elapsed.compareTo(Duration.ofSeconds(3)) < 0, "response body read should be bounded");
        assertTrue(clientDisconnected.await(3, TimeUnit.SECONDS), "timeout should cancel the active response body");
    }

    @Test
    void fallsBackToTextAfterVisionRequestFailure() throws Exception {
        AtomicInteger requestNumber = new AtomicInteger();
        server = server(exchange -> {
            int number = requestNumber.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] payload = (number == 1 ? "vision unavailable" : "{\"choices\":[{\"message\":{\"content\":\"text report\"}}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(number == 1 ? 503 : 200, payload.length);
            try (var output = exchange.getResponseBody()) {
                output.write(payload);
            }
        });
        AgentReportClient reportClient = client(Duration.ofSeconds(3));
        AgentCompletionClient completionClient = new AgentCompletionClient(
                mock(AgentVisionClient.class), reportClient);

        AgentCompletionClient.FeedbackCompletion completion = completionClient.completeFeedbackReport(
                "生成反馈报告", List.of(new com.tongji.agent.tool.PostImagesTool.Image(1, "https://image.test/a.jpg")),
                ReportDeadline.unlimited());

        assertEquals("text report", completion.content());
        assertFalse(completion.imagesAnalyzed());
        assertEquals(2, requestNumber.get());
    }

    private AgentReportClient client(Duration requestTimeout) {
        return client("http://127.0.0.1:" + server.getAddress().getPort(), Math.toIntExact(requestTimeout.toSeconds()));
    }

    private AgentReportClient client(String url, int requestSeconds) {
        AgentTaskProperties properties = new AgentTaskProperties(60, 20, 3, 10, 60, 20, 3, 300, requestSeconds, 1);
        DeepSeekConnectionProperties connectionProperties = new DeepSeekConnectionProperties();
        connectionProperties.setBaseUrl(url);
        connectionProperties.setApiKey("unit-test-key");
        return new AgentReportClient(new DeepSeekChatProperties(), connectionProperties, properties, new ObjectMapper());
    }

    private static List<DeepSeekApi.ChatCompletionMessage> messages() {
        return List.of(new DeepSeekApi.ChatCompletionMessage("report", DeepSeekApi.ChatCompletionMessage.Role.USER));
    }

    private static HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(new DeepSeekChatProperties().getCompletionsPath(), handler);
        server.start();
        return server;
    }
}
