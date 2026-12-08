package com.pr.automation.llm.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;

// claude CLI 호출의 토큰 사용량과 비용 - Slack 알림과 실행 기록에 남긴다
@Getter
@JsonIgnoreProperties(ignoreUnknown = true)
public class LlmUsage {
    private final long inputTokens; // 캐시에 없어 새로 처리한 입력
    private final long cacheCreationTokens; // 캐시에 기록한 입력 - 입력가의 1.25배로 과금
    private final long cacheReadTokens; // 캐시에서 재사용한 입력 - 입력가의 0.1배로 과금
    private final long outputTokens;
    private final long durationMs;
    private final double costUsd;

    @JsonCreator
    public LlmUsage(
            @JsonProperty("inputTokens") long inputTokens,
            @JsonProperty("cacheCreationTokens") long cacheCreationTokens,
            @JsonProperty("cacheReadTokens") long cacheReadTokens,
            @JsonProperty("outputTokens") long outputTokens,
            @JsonProperty("durationMs") long durationMs,
            @JsonProperty("costUsd") double costUsd) {
        this.inputTokens = inputTokens;
        this.cacheCreationTokens = cacheCreationTokens;
        this.cacheReadTokens = cacheReadTokens;
        this.outputTokens = outputTokens;
        this.durationMs = durationMs;
        this.costUsd = costUsd;
    }

    public static LlmUsage zero() {
        return new LlmUsage(0L, 0L, 0L, 0L, 0L, 0.0);
    }

    @JsonIgnore
    public long getTotalTokens() {
        return inputTokens + cacheCreationTokens + cacheReadTokens + outputTokens;
    }

    // 여러 건이 함께 쓴 호출 1회의 1건 몫 - 토큰은 내림이라 합계가 원래보다 최대 count-1만큼 적을 수 있다
    public LlmUsage divide(int count) {
        if (count <= 1) {
            return this;
        }
        return new LlmUsage(
                inputTokens / count,
                cacheCreationTokens / count,
                cacheReadTokens / count,
                outputTokens / count,
                durationMs / count,
                costUsd / count);
    }

    public LlmUsage add(LlmUsage other) {
        if (other == null) {
            return this;
        }
        return new LlmUsage(
                this.inputTokens + other.inputTokens,
                this.cacheCreationTokens + other.cacheCreationTokens,
                this.cacheReadTokens + other.cacheReadTokens,
                this.outputTokens + other.outputTokens,
                this.durationMs + other.durationMs,
                this.costUsd + other.costUsd);
    }
}
