package com.mnemoscape.ai.compression;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.advisor.api.AdvisedRequest;
import org.springframework.ai.chat.client.advisor.api.AdvisedResponse;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * R10 — ContextWindowAdvisor 单元测试。
 */
class ContextWindowAdvisorTest {

    private SlidingWindowCompressor sliding;
    private SummaryCompressor summarizer;
    private EntityExtractionCompressor entity;
    private ContextWindowAdvisor advisor;

    @BeforeEach
    void setUp() {
        sliding = new SlidingWindowCompressor(10);
        // 摘要器用占位 key，避免依赖真实 LLM
        summarizer = new SummaryCompressor("nvapi-placeholder-test", "https://test", "");
        // 实体抽取器需要一个 EntityExtractor 实例（用 null + Mock）
        entity = new EntityExtractionCompressor(new com.mnemoscape.ai.service.EntityExtractor() {
            @Override
            public com.mnemoscape.ai.model.dto.EntityExtractResponse extract(
                    com.mnemoscape.ai.model.dto.EntityExtractRequest req) {
                com.mnemoscape.ai.model.dto.EntityExtractResponse r =
                        new com.mnemoscape.ai.model.dto.EntityExtractResponse();
                r.setPeople(java.util.List.of("朋友"));
                r.setObjects(java.util.List.of("咖啡"));
                return r;
            }
        });
        advisor = new ContextWindowAdvisor(100, 1000, sliding, summarizer, entity);
    }

    @Test
    @DisplayName("1) Advisor: 短文本 token < soft 不压缩（直通）")
    void shortTextPassThrough() {
        String text = "短的问候"; // ~5 tokens
        String out = advisor.compressWith(text, advisor.pickStrategy(text));
        assertNotNull(out);
        // sliding 仍会做基本格式化（[USER] 标签等），但 turn 全保留
        assertTrue(out.contains("短的问候"));
    }

    @Test
    @DisplayName("2) Advisor: token 在 soft~hard 之间选 sliding-window")
    void middleRangeUsesSliding() {
        // 制造约 200 token 的文本
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 400; i++) sb.append('中');
        String text = sb.toString();
        ContextCompressor chosen = advisor.pickStrategy(text);
        assertEquals("sliding-window", chosen.name(),
                "soft=100 hard=1000，200 tokens 应走 sliding");
    }

    @Test
    @DisplayName("3) Advisor: token > hard 且含情感词 → 走 summary")
    void highTokensWithEmotionGoesSummary() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) sb.append('中');
        sb.append(" 我感到很难过，希望有人陪。");
        String text = sb.toString();
        ContextCompressor chosen = advisor.pickStrategy(text);
        assertEquals("summary", chosen.name(),
                "硬上限之上的情感文本应触发 LLM 摘要");
    }

    @Test
    @DisplayName("4) Advisor: token > hard 但事实型 → 走 entity-extraction")
    void highTokensFactualGoesEntity() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) sb.append('中');
        sb.append(" 用户问：和朋友在咖啡馆的回忆");
        String text = sb.toString();
        ContextCompressor chosen = advisor.pickStrategy(text);
        assertEquals("entity-extraction", chosen.name(),
                "硬上限之上、缺情感词的应走实体抽取");
    }

    @Test
    @DisplayName("5) Advisor: getName / getOrder 暴露 Spring AI 集成契约")
    void springAiContract() {
        assertEquals("R10-ContextWindowAdvisor", advisor.getName());
        // HIGHEST_PRECEDENCE + 100，应当早于绝大多数业务 Advisor
        assertTrue(advisor.getOrder() < 1000,
                "Advisor order 应在靠前位置以便尽早压缩");
    }

    @Test
    void advisorCallPassesShortRequestThrough() {
        AdvisedRequest request = AdvisedRequest.builder()
                .withChatModel(mock(ChatModel.class))
                .withUserText("短的问候")
                .build();
        AdvisedResponse response = mock(AdvisedResponse.class);

        assertSame(response, advisor.aroundCall(request, next -> {
            assertSame(request, next);
            return response;
        }));
    }

    @Test
    void advisorStreamForwardsCompressedContextAndAllResponses() {
        String text = "中".repeat(400);
        AdvisedRequest request = AdvisedRequest.builder()
                .withChatModel(mock(ChatModel.class))
                .withMessages(List.of(new SystemMessage("保留系统提示"), new UserMessage(text)))
                .withAdviseContext(Map.of("existing", "value"))
                .withToolContext(Map.of("tool", "value"))
                .build();
        AdvisedResponse first = mock(AdvisedResponse.class);
        AdvisedResponse second = mock(AdvisedResponse.class);

        List<AdvisedResponse> responses = advisor.aroundStream(request, next -> {
            assertEquals(Boolean.TRUE, next.adviseContext().get("r10.compressed.applied"));
            assertTrue(next.adviseContext().get("r10.compressed.user").toString().contains("保留系统提示"));
            assertEquals("value", next.adviseContext().get("existing"));
            assertEquals(request.messages(), next.messages());
            assertEquals(request.toolContext(), next.toolContext());
            return Flux.just(first, second);
        }).collectList().block();

        assertEquals(List.of(first, second), responses);
        assertFalse(request.adviseContext().containsKey("r10.compressed.applied"));
    }

    @Test
    @DisplayName("6) Advisor: 超过滑动窗口的历史轮次被截断")
    void compressionRatioObservable() {
        String text = ("User: " + "中".repeat(40) + "\n").repeat(20);
        int before = advisor.estimateTokens(text);
        ContextCompressor strategy = advisor.pickStrategy(text);
        assertSame(sliding, strategy);
        String compressed = advisor.compressWith(text, strategy);
        int after = advisor.estimateTokens(compressed);
        assertTrue(after < before,
                "截断旧轮次后 token 应减少，实际 before=" + before + " after=" + after);
    }
}
