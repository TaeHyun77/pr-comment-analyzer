package com.pr.automation.analysis.comment.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

// 리뷰어 코멘트에서 뽑은 검증 가능한 주장 하나와 판단 결과
@Getter
@JsonIgnoreProperties(ignoreUnknown = true)
@NoArgsConstructor
@AllArgsConstructor
public class AnalysisClaim {
    public static final String CONFIRMED = "확인됨";
    public static final String REFUTED = "반박됨";
    public static final String UNVERIFIABLE = "확인 불가";
    private static final List<String> STATUSES = Arrays.asList(CONFIRMED, REFUTED, UNVERIFIABLE);

    private String claim;
    private String status;
    private List<AnalysisEvidence> evidence = new ArrayList<>();

    @JsonIgnore
    public boolean hasValidStatus() {
        return STATUSES.contains(status);
    }

    // 인용 검사에서 근거가 모두 빠지면 코드로 확인했다는 판단을 유지할 수 없다
    public AnalysisClaim withEvidence(List<AnalysisEvidence> kept) {
        String nextStatus = kept.isEmpty() && !UNVERIFIABLE.equals(status) ? UNVERIFIABLE : status;
        return new AnalysisClaim(claim, nextStatus, kept);
    }
}
