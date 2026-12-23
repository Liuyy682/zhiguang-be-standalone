package com.tongji.agent.context;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.*;

class ContextBudgetPropertiesTest {
    @ParameterizedTest
    @CsvSource({
            "10,0,5,4,1,1,1,1", "10,-1,5,4,1,1,1,1", "10,10,5,4,1,1,1,1", "9,10,5,4,1,1,1,1",
            "10,1,0,1,1,1,1,1", "10,1,10,1,1,1,1,1", "10,1,5,0,1,1,1,1", "10,1,5,6,1,1,1,1",
            "10,1,5,4,0,1,1,1", "10,1,5,4,1,-1,1,1", "10,1,5,4,1,1,0,1", "10,1,5,4,1,0,-1,1",
            "10,1,5,4,1,1,-1,1", "10,1,5,4,1,1,1,0", "10,1,5,4,1,1,1,8001"
    })
    void rejectsInvalidLimits(long total, long reserved, long history, long tools, long threshold,
                              int images, int cost, int page) {
        assertThatIllegalArgumentException().isThrownBy(() -> new ContextBudgetProperties(
                total, reserved, history, tools, threshold, images, cost, page));
    }

    @Test
    void acceptsInclusiveBounds() {
        assertThat(ContextBudgetProperties.defaults().maxInputBytes()).isEqualTo(65536);
        assertThat(new ContextBudgetProperties(2, 1, 1, 1, 1, 0, 0, 1).maxInputBytes()).isOne();
        assertThat(new ContextBudgetProperties(Long.MAX_VALUE, 1, 1, 1, 1,
                Integer.MAX_VALUE, Integer.MAX_VALUE, 8000).maxInputBytes()).isEqualTo(Long.MAX_VALUE - 1);
    }
}
