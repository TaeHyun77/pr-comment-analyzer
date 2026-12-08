package com.pr.automation.github;

import com.pr.automation.config.properties.GithubProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GithubClientTest {

    private static final String COMPARE_URL = "/repos/{owner}/{repo}/compare/{basehead}";

    private RestTemplate rt;
    private GithubClient client;
    private AtomicInteger sleepCount;

    @BeforeEach
    void setUp() {
        rt = mock(RestTemplate.class);
        sleepCount = new AtomicInteger();
        client = new TestGithubClient(rt, new GithubProperties("ghp_token", "me", "secret", null, 3, 10000), sleepCount);
    }

    @Test
    void 토큰_없으면_모든_조회가_empty() {
        GithubClient disabled = new GithubClient(rt, new GithubProperties("", "me", "secret", null, 3, 10000));

        assertThat(disabled.fetchReviewComment("me/repo", 1L)).isEmpty();
        assertThat(disabled.fetchChangedFiles("me/repo", "base1", "head1")).isEmpty();
    }

    @Test
    void splitRepo_형식_불량은_empty() {
        assertThat(client.fetchChangedFiles("invalid", "base1", "head1")).isEmpty();
    }

    @Test
    void fetchChangedFiles_base와_head를_세_점으로_이어_비교하고_변경파일_리스트를_반환한다() {
        GithubClient.GhChangedFile f =
                new GithubClient.GhChangedFile("src/Foo.java", "modified", "@@ -1 +1 @@\n+x", 2, 1);
        when(rt.getForObject(eq(COMPARE_URL), eq(GithubClient.GhCompare.class),
                eq("me"), eq("repo"), eq("base1...head1")))
                .thenReturn(new GithubClient.GhCompare(new GithubClient.GhChangedFile[] {f}));

        Optional<List<GithubClient.ChangedFile>> result = client.fetchChangedFiles("me/repo", "base1", "head1");

        assertThat(result).isPresent();
        assertThat(result.get()).hasSize(1);
        assertThat(result.get().get(0).getFilename()).isEqualTo("src/Foo.java");
        assertThat(result.get().get(0).getPatch()).isEqualTo("@@ -1 +1 @@\n+x");
        assertThat(sleepCount.get()).isZero();
    }

    @Test
    void fetchChangedFiles_변경파일이_없는_응답은_빈_리스트를_반환한다() {
        when(rt.getForObject(eq(COMPARE_URL), eq(GithubClient.GhCompare.class),
                eq("me"), eq("repo"), eq("base1...head1")))
                .thenReturn(new GithubClient.GhCompare(null));

        Optional<List<GithubClient.ChangedFile>> result = client.fetchChangedFiles("me/repo", "base1", "head1");

        assertThat(result).isPresent();
        assertThat(result.get()).isEmpty();
    }

    @Test
    void fetchChangedFiles_일시오류는_재시도후_성공하면_리스트를_반환한다() {
        when(rt.getForObject(eq(COMPARE_URL), eq(GithubClient.GhCompare.class),
                eq("me"), eq("repo"), eq("base1...head1")))
                .thenThrow(serverError(HttpStatus.SERVICE_UNAVAILABLE))
                .thenThrow(clientError(HttpStatus.TOO_MANY_REQUESTS))
                .thenReturn(new GithubClient.GhCompare(new GithubClient.GhChangedFile[0]));

        Optional<List<GithubClient.ChangedFile>> result = client.fetchChangedFiles("me/repo", "base1", "head1");

        assertThat(result).isPresent();
        verify(rt, times(3)).getForObject(eq(COMPARE_URL), eq(GithubClient.GhCompare.class),
                eq("me"), eq("repo"), eq("base1...head1"));
        assertThat(sleepCount.get()).isEqualTo(2);
    }

    @Test
    void fetchChangedFiles_일시오류가_계속되면_재시도_소진후_empty() {
        when(rt.getForObject(eq(COMPARE_URL), eq(GithubClient.GhCompare.class),
                eq("me"), eq("repo"), eq("base1...head1")))
                .thenThrow(serverError(HttpStatus.BAD_GATEWAY));

        assertThat(client.fetchChangedFiles("me/repo", "base1", "head1")).isEmpty();
        verify(rt, times(3)).getForObject(eq(COMPARE_URL), eq(GithubClient.GhCompare.class),
                eq("me"), eq("repo"), eq("base1...head1"));
        // 마지막 시도 후엔 sleep 없이 즉시 종료
        assertThat(sleepCount.get()).isEqualTo(2);
    }

    @Test
    void fetchChangedFiles_영구오류_404는_재시도없이_즉시_empty() {
        when(rt.getForObject(eq(COMPARE_URL), eq(GithubClient.GhCompare.class),
                eq("me"), eq("repo"), eq("base1...head1")))
                .thenThrow(clientError(HttpStatus.NOT_FOUND));

        assertThat(client.fetchChangedFiles("me/repo", "base1", "head1")).isEmpty();
        verify(rt, times(1)).getForObject(eq(COMPARE_URL), eq(GithubClient.GhCompare.class),
                eq("me"), eq("repo"), eq("base1...head1"));
        assertThat(sleepCount.get()).isZero();
    }

    @Test
    void fetchChangedFiles_네트워크오류_모두_실패시_empty() {
        when(rt.getForObject(eq(COMPARE_URL), eq(GithubClient.GhCompare.class),
                eq("me"), eq("repo"), eq("base1...head1")))
                .thenThrow(new ResourceAccessException("connect timed out"));

        assertThat(client.fetchChangedFiles("me/repo", "base1", "head1")).isEmpty();
        verify(rt, times(3)).getForObject(eq(COMPARE_URL), eq(GithubClient.GhCompare.class),
                eq("me"), eq("repo"), eq("base1...head1"));
        assertThat(sleepCount.get()).isEqualTo(2);
    }

    // --- 헬퍼 ---

    private static HttpClientErrorException clientError(HttpStatus status) {
        return HttpClientErrorException.create(status, status.getReasonPhrase(), null,
                "{}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    private static HttpServerErrorException serverError(HttpStatus status) {
        return HttpServerErrorException.create(status, status.getReasonPhrase(), null,
                "{}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    /**
     * 재시도 백오프 sleep을 no-op으로 만들어 테스트 시간을 단축. 호출 횟수만 카운트.
     */
    private static class TestGithubClient extends GithubClient {
        private final AtomicInteger counter;

        TestGithubClient(RestTemplate rt, GithubProperties props, AtomicInteger counter) {
            super(rt, props);
            this.counter = counter;
        }

        @Override
        protected boolean sleepWithFullJitter(long maxMillis) {
            counter.incrementAndGet();
            return true;
        }
    }
}
