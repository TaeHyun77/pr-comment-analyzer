package com.pr.automation.webhook.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.Map;

// GitHub 웹훅이 보내는 JSON 페이로드 원본을 매핑하는 DTO
@Getter
@NoArgsConstructor
@AllArgsConstructor
public class WebhookPayload {

    private String action; // 이벤트의 동작. 코멘트 생성이면 "created"

    private Comment comment;

    @JsonProperty("pull_request")
    private PullRequest pullRequest;

    private Issue issue;

    private Review review;

    private Repository repository;

    // pull_request_review 이벤트의 리뷰 - 리뷰 총평 본문과 승인·변경 요청 상태
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Review {
        private long id;
        private String body; // Approve만 눌렀거나 단일 코멘트로 생성된 리뷰면 빈 문자열
        private String state; // approved / changes_requested / commented / dismissed
        private User user;

        @JsonProperty("html_url")
        private String htmlUrl;
    }

    // 리뷰 코멘트·이슈 코멘트 이벤트의 코멘트 - 본문, 작성자, 코드 위치
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Comment {
        private long id;
        private String body;
        private String path;

        private Integer line;

        @JsonProperty("subject_type")
        private String subjectType;

        private String side;

        @JsonProperty("start_line")
        private Integer startLine; // 멀티라인 코멘트의 시작 라인 (단일 라인이면 null)

        @JsonProperty("original_line")
        private Integer originalLine;

        @JsonProperty("html_url")
        private String htmlUrl;
        private User user;

        @JsonProperty("in_reply_to_id")
        private Long inReplyToId;
    }

    // 코멘트가 달린 PR - 번호, 제목, 본문, 작성자, head·base 커밋
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PullRequest {
        private int number;
        private String title;
        private String body;
        private User user;
        private Branch head;
        private Branch base;

        private Boolean draft;

        @JsonProperty("html_url")
        private String htmlUrl;
    }

    // PR의 head·base 브랜치 - head는 체크아웃할 커밋, base는 변경 파일 diff를 구할 비교 기준
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Branch {
        private String sha;
        private String ref;
    }

    // issue_comment 이벤트의 이슈 - pull_request 필드로 PR 코멘트인지 구분
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Issue {
        private int number;
        private String title;
        private String body;
        private User user;

        @JsonProperty("pull_request")
        private Map<String, Object> pullRequest;
    }

    // 이벤트가 발생한 저장소
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Repository {
        @JsonProperty("full_name")
        private String fullName;

        private String name;
        private User owner;
    }

    // 코멘트·리뷰·PR 작성자 - 봇 여부 판단에 type을 쓴다
    @Getter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class User {
        private String login;
        private String type;
    }
}
