package com.pr.automation.analysis.comment.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

// 근거 인용 검사의 집계
@Getter
@NoArgsConstructor
@AllArgsConstructor
public class AnalysisCitationCheck {
    @JsonProperty("checked")
    private int checked; // 처음 검사한 근거 수

    @JsonProperty("mismatched")
    private int mismatched; // 처음 검사에서 불일치한 근거 수

    @JsonProperty("fix_requested")
    private boolean fixRequested;

    @JsonProperty("removed")
    private int removed; // 수정 요청 후에도 불일치하여 결과에서 뺀 근거 수
}
