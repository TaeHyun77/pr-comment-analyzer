package com.pr.automation.github;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

// GitHub 응답 DTO가 setter 없이 필드로 매핑되는지 - GithubClientTest는 RestTemplate을 목으로 대체해 JSON 변환을 거치지 않는다
class GithubResponseMappingTest {
    // RestTemplate이 쓰는 스프링 기본 ObjectMapper와 같은 설정 (모르는 필드 무시)
    private final ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json().build();

    @Test
    void 리뷰_코멘트_응답을_중첩_객체와_snake_case_필드까지_매핑한다() throws IOException {
        String json = "{\"id\":11,\"body\":\"리뷰\",\"user\":{\"login\":\"reviewer\",\"type\":\"User\"},"
                + "\"in_reply_to_id\":10,\"pull_request_review_id\":5,\"html_url\":\"https://github.com/c/11\","
                + "\"path\":\"src/A.java\",\"line\":7,\"side\":\"RIGHT\",\"start_line\":5,\"original_line\":6,"
                + "\"subject_type\":\"line\",\"node_id\":\"unknown\"}";

        GithubClient.GhComment comment = objectMapper.readValue(json, GithubClient.GhComment.class);

        assertThat(comment.getId()).isEqualTo(11L);
        assertThat(comment.getBody()).isEqualTo("리뷰");
        assertThat(comment.getUser().getLogin()).isEqualTo("reviewer");
        assertThat(comment.getInReplyToId()).isEqualTo(10L);
        assertThat(comment.getPullRequestReviewId()).isEqualTo(5L);
        assertThat(comment.getHtmlUrl()).isEqualTo("https://github.com/c/11");
        assertThat(comment.getPath()).isEqualTo("src/A.java");
        assertThat(comment.getLine()).isEqualTo(7);
        assertThat(comment.getSide()).isEqualTo("RIGHT");
        assertThat(comment.getStartLine()).isEqualTo(5);
        assertThat(comment.getOriginalLine()).isEqualTo(6);
        assertThat(comment.getSubjectType()).isEqualTo("line");
    }

    @Test
    void PR_응답을_head와_함께_매핑한다() throws IOException {
        String json = "{\"title\":\"제목\",\"body\":\"본문\",\"head\":{\"sha\":\"abc123\",\"ref\":\"feat\"},\"number\":3}";

        GithubClient.GhPull pull = objectMapper.readValue(json, GithubClient.GhPull.class);

        assertThat(pull.getTitle()).isEqualTo("제목");
        assertThat(pull.getBody()).isEqualTo("본문");
        assertThat(pull.getHead().getSha()).isEqualTo("abc123");
    }

    @Test
    void 커밋_비교_응답의_변경_파일_목록을_매핑한다() throws IOException {
        String json = "{\"status\":\"ahead\",\"merge_base_commit\":{\"sha\":\"m\"},"
                + "\"files\":[{\"filename\":\"src/A.java\",\"status\":\"modified\",\"patch\":\"@@ -1 +1 @@\","
                + "\"additions\":2,\"deletions\":1,\"sha\":\"x\"}]}";

        GithubClient.GhCompare compare = objectMapper.readValue(json, GithubClient.GhCompare.class);

        assertThat(compare.getFiles()).hasSize(1);
        GithubClient.GhChangedFile file = compare.getFiles()[0];
        assertThat(file.getFilename()).isEqualTo("src/A.java");
        assertThat(file.getStatus()).isEqualTo("modified");
        assertThat(file.getPatch()).isEqualTo("@@ -1 +1 @@");
        assertThat(file.getAdditions()).isEqualTo(2);
        assertThat(file.getDeletions()).isEqualTo(1);
    }
}
