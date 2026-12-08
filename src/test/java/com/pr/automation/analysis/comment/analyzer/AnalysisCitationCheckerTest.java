package com.pr.automation.analysis.comment.analyzer;

import com.pr.automation.analysis.comment.dto.AnalysisClaim;
import com.pr.automation.analysis.comment.dto.AnalysisEvidence;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AnalysisCitationCheckerTest {
    @TempDir
    Path checkout;

    @BeforeEach
    void setUp() throws IOException {
        Path file = checkout.resolve("src/Foo.java");
        Files.createDirectories(file.getParent());
        Files.write(file, Arrays.asList(
                "class Foo {",
                "    int count(List<String> items) {",
                "        return items.size();",
                "    }",
                "}"), StandardCharsets.UTF_8);
    }

    @Test
    void 인용이_줄_범위_안에_있으면_통과한다() {
        assertThat(check(evidence("src/Foo.java", 2, 3,
                "int count(List<String> items) {\n        return items.size();"))).isEmpty();
    }

    @Test
    void 들여쓰기와_줄바꿈_차이는_무시한다() {
        assertThat(check(evidence("src/Foo.java", 2, 3,
                "int count(List<String> items) { return items.size();"))).isEmpty();
        assertThat(check(evidence("./src/Foo.java", 3, 3, "return items.size();"))).isEmpty();
    }

    @Test
    void 인용이_다른_줄에_있으면_불일치다() {
        assertThat(check(evidence("src/Foo.java", 1, 1, "return items.size();")))
                .extracting(AnalysisCitationChecker.Mismatch::getReason).containsExactly("인용한 코드가 해당 줄 범위에 없음");
    }

    @Test
    void 지어낸_코드는_불일치다() {
        assertThat(check(evidence("src/Foo.java", 1, 5, "return items.isEmpty();"))).hasSize(1);
    }

    @Test
    void 파일이_없거나_범위가_파일을_넘으면_불일치다() {
        assertThat(check(evidence("src/Bar.java", 1, 1, "class Bar")))
                .extracting(AnalysisCitationChecker.Mismatch::getReason)
                .containsExactly("파일 없음");
        assertThat(check(evidence("src/Foo.java", 4, 9, "}"))).extracting(AnalysisCitationChecker.Mismatch::getReason)
                .containsExactly("파일 길이(5줄)를 넘는 줄 범위");
    }

    @Test
    void 체크아웃_밖_경로는_읽지_않는다() throws IOException {
        Files.write(checkout.getParent().resolve("secret.txt"), Collections.singletonList("token"),
                StandardCharsets.UTF_8);
        assertThat(check(evidence("../secret.txt", 1, 1, "token")))
                .extracting(AnalysisCitationChecker.Mismatch::getReason)
                .containsExactly("저장소 밖 경로");
    }

    @Test
    void 넓은_범위로_아무_인용이나_통과시키지_않는다() {
        assertThat(check(evidence("src/Foo.java", 1, AnalysisCitationChecker.MAX_RANGE_LINES + 1, "class Foo {")))
                .hasSize(1);
    }

    @Test
    void 불일치한_근거를_빼고_근거가_없어진_주장은_확인_불가로_바꾼다() {
        AnalysisClaim confirmed = new AnalysisClaim("size를 센다", AnalysisClaim.CONFIRMED, Arrays.asList(
                evidence("src/Foo.java", 3, 3, "return items.size();"),
                evidence("src/Foo.java", 3, 3, "지어낸 코드")));
        AnalysisClaim refuted = new AnalysisClaim("null을 반환한다", AnalysisClaim.REFUTED,
                Collections.singletonList(evidence("src/Foo.java", 1, 1, "return null;")));
        List<AnalysisClaim> claims = Arrays.asList(confirmed, refuted);

        List<AnalysisClaim> result =
                AnalysisCitationChecker.removeMismatched(claims, AnalysisCitationChecker.check(checkout, claims));

        assertThat(result.get(0).getStatus()).isEqualTo(AnalysisClaim.CONFIRMED);
        assertThat(result.get(0).getEvidence())
                .extracting(AnalysisEvidence::getQuote)
                .containsExactly("return items.size();");
        assertThat(result.get(1).getStatus()).isEqualTo(AnalysisClaim.UNVERIFIABLE);
        assertThat(result.get(1).getEvidence()).isEmpty();
    }

    private List<AnalysisCitationChecker.Mismatch> check(AnalysisEvidence evidence) {
        return AnalysisCitationChecker.check(checkout, Collections.singletonList(
                new AnalysisClaim("주장", AnalysisClaim.CONFIRMED, Collections.singletonList(evidence))));
    }

    private static AnalysisEvidence evidence(String path, int start, int end, String quote) {
        return new AnalysisEvidence(path, start, end, quote);
    }
}
