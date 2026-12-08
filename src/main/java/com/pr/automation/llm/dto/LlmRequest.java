package com.pr.automation.llm.dto;

import lombok.Builder;
import lombok.Getter;

import java.nio.file.Path;

// 파이프라인 단계별 claude 호출 요청 - 단계마다 모델과 허용 도구가 달라 호출 단위로 지정한다
@Getter
@Builder
public class LlmRequest {
    private final String systemPrompt;
    private final String userPrompt;
    private final Path workingDir;
    private final String model;
    private final String effort;
    private final String tools; // 공백 구분, 빈 문자열이면 도구 없이 실행
}
