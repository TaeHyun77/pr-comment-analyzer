package com.pr.automation.analysis.comment.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

// 주장의 근거가 되는 코드 위치와 인용 - 인용 검사가 체크아웃의 실제 줄과 대조
@Getter
@JsonIgnoreProperties(ignoreUnknown = true)
@NoArgsConstructor
@AllArgsConstructor
public class AnalysisEvidence {
    private String path; // 저장소 루트 기준 상대 경로

    @JsonProperty("start_line")
    private int startLine;

    @JsonProperty("end_line")
    private int endLine;

    private String quote; // 해당 줄 범위에서 그대로 복사한 코드
}
