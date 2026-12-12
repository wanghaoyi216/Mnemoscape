package com.mnemoscape.ai.compression;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.advisor.api.AdvisedRequest;
import org.springframework.ai.chat.client.advisor.api.AdvisedResponse;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.client.advisor.api.CallAroundAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAroundAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAroundAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAroundAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.List;

/**
 * R10 — 上下文窗口 Advisor (ContextWindowAdvisor)。
 *
 * <p>Spring AI 的 {@link Advisor} 实现，包裹在 LLM 调用之前；根据当前请求的
 * 估算 token 数自动挑选压缩策略，目标是"在到达上游之前"把 prompt 压到
 * {@code softLimitTokens} 以内。
 *
 * <p>三道阈值：
 * <ol>
 *   <li>{@code token < softLimit * 0.7}        —— 直通（不压缩）；</li>
 *   <li>{@code softLimit * 0.7 <= token < limit} —— 滑动窗口（廉价）；</li>
 *   <li>{@code token >= limit}                  —— LLM 摘要 或 实体抽取（高失真/低延迟？）。</li>
 * </ol>
 *
 * <p>策略在第三档里二选一：含有大量"我想 / 我感觉 / 我希望"等情感词 → 用摘要；
 * 偏事实/问答/RAG → 用实体抽取。
 */
@Component
public class ContextWindowAdvisor implements CallAroundAdvisor, StreamAroundAdvisor {

    private static final Logger log = LoggerFactory.getLogger(ContextWindowAdvisor.class);

    /** Mnemoscape 的上下文窗口策略（按 Nacos 配置动态覆盖，默认给到 16k） */
    private final int softLimitTokens;
    private final int hardLimitTokens;

    private final SlidingWindowCompressor sliding;
    private final SummaryCompressor summarizer;
    private final EntityExtractionCompressor entity;

    public ContextWindowAdvisor(
            @Value("${mnemoscape.ai.compression.soft-limit-tokens:6000}") int softLimitTokens,
            @Value("${mnemoscape.ai.compression.hard-limit-tokens:12000}") int hardLimitTokens,
            SlidingWindowCompressor sliding,
            SummaryCompressor summarizer,
            EntityExtractionCompressor entity) {
        this.softLimitTokens = softLimitTokens;
        this.hardLimitTokens = hardLimitTokens;
        this.sliding = sliding;
        this.summarizer = summarizer;
        this.entity = entity;
    }

    @PostConstruct
    void init() {
        log.info("[ContextWindowAdvisor] R10 ready: soft={} hard={} strategies=[{},{},{}]",
                softLimitTokens, hardLimitTokens,
                sliding.name(), summarizer.name(), entity.name());
    }

    // ---------- Advisor contract ----------

    @Override
    public String getName() { return "R10-ContextWindowAdvisor"; }

    @Override
    public int getOrder() { return Ordered.HIGHEST_PRECEDENCE + 100; }

    @Override
    public AdvisedResponse aroundCall(AdvisedRequest request, CallAroundAdvisorChain chain) {
        return chain.nextAroundCall(compressIfNeeded(request));
    }

    @Override
    public Flux<AdvisedResponse> aroundStream(AdvisedRequest request, StreamAroundAdvisorChain chain) {
        return chain.nextAroundStream(compressIfNeeded(request));
    }

    // ---------- 核心逻辑 ----------

    /**
     * 把当前请求里的"历史轮次"抽取出来，跑选中的压缩器，再把 prompt 重新拼回去。
     * 抽取策略：把所有 user/assistant 文本拼成一个连续串，每隔 200 token
     * 切一刀作为"模拟 turn"。这与 Mnemoscape 现行的 ChatReasoner.prompt 构造
     * 方式一致（见 {@code ChatReasoner.buildPrompt()}）。
     */
    public AdvisedRequest compressIfNeeded(AdvisedRequest request) {
        String original = extractUserPrompt(request);
        int tokens = sliding.estimateTokens(original);
        if (tokens < softLimitTokens) {
            log.debug("[R10] pass-through, tokens={} (< soft {})", tokens, softLimitTokens);
            return request;
        }

        List<ContextCompressor.Turn> turns = pseudoTurns(original);
        ContextCompressor chosen = chooseStrategy(original, tokens);
        String systemPrompt = extractPromptText(request.systemText(), request.messages(), MessageType.SYSTEM);
        String compressed = chosen.compress(systemPrompt, turns);
        int after = sliding.estimateTokens(compressed);

        log.info("[R10] compress: {} -> {} tokens (saved {}, strategy={})",
                tokens, after, tokens - after, chosen.name());

        // 把压缩结果放到 Advisor 上下文中，保留原请求的消息和模型选项。
        return request.updateContext(context -> {
            context.put("r10.compressed.user", compressed);
            context.put("r10.compressed.applied", Boolean.TRUE);
            return context;
        });
    }

    private ContextCompressor chooseStrategy(String text, int tokens) {
        if (tokens < softLimitTokens) {
            return sliding; // 不会到这里，保留以防 softLimit 被运行时调小
        }
        if (tokens < hardLimitTokens) {
            return sliding;
        }
        // 第三档：含强情感词 → 摘要；否则 → 实体抽取（更稳定、无外部依赖）
        String lower = text.toLowerCase();
        if (lower.contains("我感") || lower.contains("我觉")
                || lower.contains("我希望") || lower.contains("我想")
                || lower.contains("i feel") || lower.contains("i wish")) {
            return summarizer;
        }
        return entity;
    }

    /** 把一段 prompt 切成伪 turn 列表（每 ~300 token 一刀） */
    private List<ContextCompressor.Turn> pseudoTurns(String text) {
        if (text == null || text.isEmpty()) return List.of();
        // 用换行 + "User:"/"Assistant:" 标记识别真实 turn；没有则整体当 user
        List<ContextCompressor.Turn> turns = new ArrayList<>();
        String[] lines = text.split("\\n");
        StringBuilder cur = new StringBuilder();
        String curRole = "user";
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("User:") || trimmed.startsWith("user:")) {
                if (cur.length() > 0) { turns.add(new ContextCompressor.Turn(curRole, cur.toString())); cur.setLength(0); }
                curRole = "user";
                cur.append(trimmed.substring(trimmed.indexOf(':') + 1).trim());
            } else if (trimmed.startsWith("Assistant:") || trimmed.startsWith("assistant:")) {
                if (cur.length() > 0) { turns.add(new ContextCompressor.Turn(curRole, cur.toString())); cur.setLength(0); }
                curRole = "assistant";
                cur.append(trimmed.substring(trimmed.indexOf(':') + 1).trim());
            } else if (!trimmed.isEmpty()) {
                if (cur.length() > 0) cur.append('\n');
                cur.append(trimmed);
            }
        }
        if (cur.length() > 0) turns.add(new ContextCompressor.Turn(curRole, cur.toString()));
        if (turns.isEmpty()) turns.add(new ContextCompressor.Turn("user", text));
        return turns;
    }

    private String extractUserPrompt(AdvisedRequest request) {
        Object cached = request.adviseContext().get("r10.compressed.user");
        if (cached instanceof String s && !s.isEmpty()) return s;
        return extractPromptText(request.userText(), request.messages(), MessageType.USER);
    }

    private String extractPromptText(String text, List<Message> messages, MessageType type) {
        if (StringUtils.hasText(text)) {
            return text;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message message = messages.get(i);
            if (message.getMessageType() == type && StringUtils.hasText(message.getContent())) {
                return message.getContent();
            }
        }
        return "";
    }

    // ---------- for tests ----------

    /** 给单测用的"强制指定策略"压缩入口 */
    public String compressWith(String text, ContextCompressor forced) {
        return forced.compress(null, pseudoTurns(text));
    }

    /** RoutingAgent 调用：根据 token 数自动挑一个最便宜的策略 */
    public ContextCompressor getDefaultCompressor() {
        return sliding;
    }

    /** RoutingAgent 调用：估算 token 数（用于策略选择） */
    public int estimateTokens(String text) {
        return sliding.estimateTokens(text);
    }

    /** RoutingAgent 调用：根据 token 数直接挑策略（同步路径，不依赖 ChatClient） */
    public ContextCompressor pickStrategy(String text) {
        int t = estimateTokens(text);
        if (t < softLimitTokens) return sliding;
        if (t < hardLimitTokens) return sliding;
        String lower = text == null ? "" : text.toLowerCase();
        if (lower.contains("我感") || lower.contains("我觉")
                || lower.contains("我希望") || lower.contains("我想")
                || lower.contains("i feel") || lower.contains("i wish")) {
            return summarizer;
        }
        return entity;
    }

    public int getSoftLimitTokens() { return softLimitTokens; }
    public int getHardLimitTokens() { return hardLimitTokens; }

    /** Stream 包装：保留原有 reactive 语义；空操作是默认值 */
    public Mono<AdvisedResponse> adviseStreamMono(AdvisedRequest request, StreamAroundAdvisorChain chain) {
        return Mono.from(aroundStream(request, chain));
    }
}
