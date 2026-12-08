package com.pr.automation.config.properties;

import lombok.AllArgsConstructor;
import lombok.Getter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.ConstructorBinding;

// 코멘트 분석 단계별 모델 설정과 실행 기록 위치 - 도구로 코드를 조사하는 분석과 짧게 끝나는 부가 호출의 모델을 나눠 고른다
@Getter
@ConstructorBinding
@ConfigurationProperties("comment-analyzer.pipeline")
@AllArgsConstructor
public class CommentAnalysisPipelineProperties {
    private final String analystModel;
    private final String analystEffort;

    // 답변 작성과 출력 형식 교정처럼 도구 없이 짧게 끝나는 호출
    private final String utilityModel;
    private final String utilityEffort;

    private final String traceDir; // 코멘트별 단계 기록을 남길 디렉터리, 비우면 기록하지 않음
}
