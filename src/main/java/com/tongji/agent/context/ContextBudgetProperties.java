package com.tongji.agent.context;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public record ContextBudgetProperties(
        @Value("${agent.context.max-total-bytes:81920}") long maxTotalBytes,
        @Value("${agent.context.reserved-output-bytes:16384}") long reservedOutputBytes,
        @Value("${agent.context.max-history-bytes:49152}") long maxHistoryBytes,
        @Value("${agent.context.max-tool-results-bytes:36864}") long maxToolResultsBytes,
        @Value("${agent.context.compact-tool-result-bytes:4096}") long compactToolResultBytes,
        @Value("${agent.context.max-images:20}") int maxImages,
        @Value("${agent.context.bytes-per-image:1536}") int bytesPerImage,
        @Value("${agent.context.readback-page-code-points:4000}") int readbackPageCodePoints) {
    public ContextBudgetProperties {
        if (reservedOutputBytes <= 0 || maxTotalBytes <= reservedOutputBytes
                || maxHistoryBytes <= 0 || maxHistoryBytes > maxTotalBytes - reservedOutputBytes
                || maxToolResultsBytes <= 0 || maxToolResultsBytes > maxHistoryBytes
                || compactToolResultBytes <= 0 || maxImages < 0 || bytesPerImage < 0
                || (maxImages > 0 && bytesPerImage == 0)
                || readbackPageCodePoints < 1 || readbackPageCodePoints > 8000) {
            throw new IllegalArgumentException("Agent 上下文预算配置无效");
        }
        Math.multiplyExact((long) maxImages, bytesPerImage);
    }

    public long maxInputBytes() {
        return maxTotalBytes - reservedOutputBytes;
    }

    public static ContextBudgetProperties defaults() {
        return new ContextBudgetProperties(81920, 16384, 49152, 36864, 4096, 20, 1536, 4000);
    }
}
