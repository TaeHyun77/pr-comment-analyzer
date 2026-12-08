package com.pr.automation.llm.dto;

import lombok.AllArgsConstructor;
import lombok.Getter;

// claude CLI 호출 1회의 결과 - 응답 본문과 사용량, 실행 기록에 남길 원본 출력을 함께 전달
@Getter
@AllArgsConstructor
public class LlmResponse {
    private final String content; // 마지막 result의 응답 본문
    private final LlmUsage usage;
    private final int numTurns;
    private final String rawOutput; // CLI 원본 출력 (stream-json이면 한 줄에 이벤트 하나)
}
