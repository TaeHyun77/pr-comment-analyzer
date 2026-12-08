package com.pr.automation.analysis.comment.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.pr.automation.llm.dto.LlmUsage;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.List;

// 에이전트가 출력한 분석 결과 JSON을 파싱하여 담는 DTO
@Getter
@Builder(toBuilder = true)
@JsonIgnoreProperties(ignoreUnknown = true)
@NoArgsConstructor
@AllArgsConstructor
public class CommentAnalysisResult {
    public static final String VERDICT_SKIPPED = "분석 생략";

    @JsonProperty("comment_summary")
    private String commentSummary; // 코멘트 요약

    @JsonProperty("current_approach")
    private String currentApproach; // 현재 구현 방식

    @JsonProperty("suggested_approach")
    private String suggestedApproach; // 리뷰어가 제안하는 대안 방식

    private String verdict; // AI의 판정 - "제안 채택 권장" / "현 구현 유지 권장" / "추가 논의 필요" + 한 줄 이유

    private String reasoning; // AI의 판정 근거 (트레이드오프 포함한 상세 설명)

    @JsonProperty("suggested_reply")
    private String suggestedReply; // 리뷰어 코멘트에 달 답변 초안

    // 이하 분석 과정의 부가 정보 - 저장·알림은 아직 위 6개 필드만 쓴다
    private String intent; // 코멘트 의도 - 버그 / 성능 / 설계 / 스타일

    private List<AnalysisClaim> claims; // 인용 검사를 통과한 근거만 남긴 주장 목록

    @JsonProperty("citation_check")
    private AnalysisCitationCheck citationCheck;

    private LlmUsage usage;

    public CommentAnalysisResult(String commentSummary, String currentApproach, String suggestedApproach,
                                 String verdict, String reasoning, String suggestedReply, LlmUsage usage) {
        this(commentSummary, currentApproach, suggestedApproach, verdict, reasoning, suggestedReply,
                null, null, null, usage);
    }

    @JsonIgnore
    public boolean isSkipped() {
        return verdict != null && verdict.trim().startsWith(VERDICT_SKIPPED);
    }
}