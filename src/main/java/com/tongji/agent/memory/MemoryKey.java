package com.tongji.agent.memory;

import java.util.Locale;

public enum MemoryKey {
    BUDGET_LIMIT(true),
    TRANSPORT_MODE(true),
    CONTENT_STYLE(true),
    TITLE_STYLE(true),
    TONE_STYLE(true),
    EMOJI_STYLE(true),
    ANSWER_STYLE(true),
    OUTPUT_FORMAT(true),
    LOCATION(true),
    REQUIRED_SECTION(false),
    FORBIDDEN_RULE(false),
    TECH_STACK(false),
    INTEREST_TOPIC(false),
    LONG_TERM_GOAL(false),
    PAST_EXPERIENCE(false);

    private final boolean singleValue;

    MemoryKey(boolean singleValue) {
        this.singleValue = singleValue;
    }

    public boolean singleValue() {
        return singleValue;
    }

    public static MemoryKey parseNullable(String value) {
        if (value == null || value.isBlank()) return null;
        return MemoryKey.valueOf(value.strip().toUpperCase(Locale.ROOT));
    }
}
