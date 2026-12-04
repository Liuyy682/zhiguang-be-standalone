package com.tongji.counter.service;

import com.tongji.counter.schema.CounterKeys;
import com.tongji.counter.schema.CounterSchema;
import com.tongji.counter.service.impl.CounterServiceImpl;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.redisson.api.RedissonClient;
import com.tongji.counter.event.CounterEventProducer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 用隔离的真实 Redis 验证计数快照批量读取。
 * mvn -Dcounter.test.redis.port=16379 -Dtest=CounterServiceRedisTest test
 */
@EnabledIfSystemProperty(named = "counter.test.redis.port", matches = "\\d+")
class CounterServiceRedisTest {
    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redis;
    private static CounterService service;
    private String entityType;

    @BeforeAll
    static void connect() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(
                System.getProperty("counter.test.redis.host", "127.0.0.1"),
                Integer.parseInt(System.getProperty("counter.test.redis.port")));
        connectionFactory = new LettuceConnectionFactory(config);
        connectionFactory.afterPropertiesSet();
        redis = new StringRedisTemplate(connectionFactory);
        assertThat(redis.execute((RedisCallback<String>) connection -> connection.ping())).isEqualTo("PONG");
        service = new CounterServiceImpl(
                redis,
                mock(CounterEventProducer.class),
                mock(ApplicationEventPublisher.class),
                mock(RedissonClient.class));
    }

    @AfterAll
    static void disconnect() {
        if (connectionFactory != null) connectionFactory.destroy();
    }

    @BeforeEach
    void createNamespace() {
        entityType = "counter-service-test-" + UUID.randomUUID();
    }

    @AfterEach
    void cleanKeys() {
        redis.delete(List.of("post-1", "post-2", "malformed", "valid", "absent").stream()
                .map(entityId -> CounterKeys.sdsKey(entityType, entityId))
                .toList());
    }

    @Test
    void returnsDecodedNonzeroSnapshot() {
        writeRaw("post-1", counters(0, 23, 9, 0, 0));

        assertThat(service.getAvailableCountsBatch(entityType, List.of("post-1"), List.of("like", "fav")))
                .isEqualTo(Map.of("post-1", Map.of("like", 23L, "fav", 9L)));
    }

    @Test
    void includesValidZeroSnapshot() {
        writeRaw("post-2", counters(0, 0, 0, 0, 0));

        assertThat(service.getAvailableCountsBatch(entityType, List.of("post-2"), List.of("like", "fav")))
                .isEqualTo(Map.of("post-2", Map.of("like", 0L, "fav", 0L)));
    }

    @Test
    void omitsMissingSnapshot() {
        assertThat(service.getAvailableCountsBatch(entityType, List.of("absent"), List.of("like"))).isEmpty();
    }

    @Test
    void omitsMalformedSnapshot() {
        writeRaw("malformed", new byte[]{1, 2, 3});

        assertThat(service.getAvailableCountsBatch(entityType, List.of("malformed"), List.of("like"))).isEmpty();
    }

    @Test
    void legacyBatchStillFillsMissingAndMalformedSnapshotsWithZero() {
        writeRaw("valid", counters(0, 17, 0, 0, 0));
        writeRaw("malformed", new byte[]{1, 2, 3});

        assertThat(service.getCountsBatch(entityType,
                List.of("valid", "absent", "malformed"), List.of("like")))
                .isEqualTo(Map.of(
                        "valid", Map.of("like", 17L),
                        "absent", Map.of("like", 0L),
                        "malformed", Map.of("like", 0L)));
    }

    private void writeRaw(String entityId, byte[] value) {
        String key = CounterKeys.sdsKey(entityType, entityId);
        redis.execute((RedisCallback<Boolean>) connection ->
                connection.stringCommands().set(key.getBytes(StandardCharsets.UTF_8), value));
    }

    private static byte[] counters(int... values) {
        ByteBuffer buffer = ByteBuffer.allocate(CounterSchema.SCHEMA_LEN * CounterSchema.FIELD_SIZE);
        for (int value : values) buffer.putInt(value);
        return buffer.array();
    }
}
