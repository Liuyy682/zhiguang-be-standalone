package com.tongji.agent.memory;

import java.util.List;
import org.junit.jupiter.api.Test;
import static com.tongji.agent.memory.MemorySceneResolver.*;
import static org.assertj.core.api.Assertions.*;

class MemorySceneResolverTest {
    @Test void scopesAndFallback() {
        for (String s : List.of("我以后写所有内容都要源码","所有内容都要打车","换成通用写作要求"))
            assertThat(resolveDetailed(s,List.of("旅游攻略")).kind()).isEqualTo(Kind.EXPLICIT_GLOBAL);
        for (String s : List.of("旅游平台缓存架构","比较旅游攻略和技术文章","所有文章和旅行指南"))
            assertThat(resolveDetailed(s,List.of("技术文章")).kind()).isEqualTo(Kind.CONFLICT);
        assertThat(analyze("源码攻略").kind()).isEqualTo(Kind.UNKNOWN);
        assertThat(analyze("数据库学习攻略")).isEqualTo(new Result(Kind.EXPLICIT_SCENE,TECH_ARTICLE));
        assertThat(resolve("写草稿",null)).isEqualTo(GENERAL_CREATION);
        assertThat(resolve("继续",List.of("通用偏好","旅游"))).isEqualTo(GLOBAL);
        assertThat(resolveFromInputs(List.of("旅游","技术博客","继续")).sceneKey()).isEqualTo(TECH_ARTICLE);
        assertThat(requireControlledScene(" travel_guide ")).isEqualTo(TRAVEL_GUIDE);
        assertThatIllegalArgumentException().isThrownBy(() -> requireControlledScene("COOKING"));
    }

    @Test void ambiguousFollowups() {
        assertThat(resolve("西湖两日游",null)).isEqualTo(TRAVEL_GUIDE);
        assertThat(resolve("Redis 缓存穿透",null)).isEqualTo(TECH_ARTICLE);
        assertThat(resolve("再帮我写一篇",List.of("并发的技术文章"))).isEqualTo(TECH_ARTICLE);
        assertThat(resolve("换个地方呢？",List.of("上海旅游攻略"))).isEqualTo(TRAVEL_GUIDE);
        assertThat(resolve("上一版再精简一下，附标题",List.of("容器"))).isEqualTo(TECH_ARTICLE);
    }
}
