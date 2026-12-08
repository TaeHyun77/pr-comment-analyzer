package com.pr.automation.analysis.comment.analyzer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pr.automation.analysis.comment.dto.AnalysisClaim;
import com.pr.automation.analysis.comment.dto.CommentAnalysisResult;
import com.pr.automation.analysis.comment.dto.CommentContext;
import com.pr.automation.config.properties.ClaudeCliProperties;
import com.pr.automation.config.properties.CommentAnalysisPipelineProperties;
import com.pr.automation.error.AutomationException;
import com.pr.automation.error.ErrorCode;
import com.pr.automation.llm.LlmClient;
import com.pr.automation.llm.dto.LlmRequest;
import com.pr.automation.llm.dto.LlmResponse;
import com.pr.automation.llm.dto.LlmUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// CLI 호출부를 목으로 바꿔 파이프라인의 흐름 제어(단계 순서, 재요청, 근거 제거, 실패 처리)만 검증한다
class CommentAnalyzerTest {
    private static final String VALID_QUOTE = "return items.size();";

    @TempDir
    Path checkout;

    @TempDir
    Path traceRoot;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private LlmClient llmClient;
    private CommentAnalyzer analyzer;

    private final CommentContext context = CommentContext.builder()
            .commentId(555L).eventType("review_comment").repoFullName("me/repo").prNumber(7)
            .prTitle("제목").prBody("본문").prAuthor("author").headSha("abc")
            .filePath("src/Foo.java").line(3).side("RIGHT").filePatch("@@ -1,1 +1,1 @@\n+x")
            .commentAuthor("reviewer").commentBody("items가 null이면 터지지 않나요?")
            .build();

    @BeforeEach
    void setUp() throws IOException {
        Path file = checkout.resolve("src/Foo.java");
        Files.createDirectories(file.getParent());
        Files.write(file, Arrays.asList("class Foo {", "    int count(List<String> items) {",
                        "        " + VALID_QUOTE, "    }", "}"),
                StandardCharsets.UTF_8);

        llmClient = mock(LlmClient.class);
        analyzer = new CommentAnalyzer(llmClient, new CommentAnalysisPromptBuilder(), objectMapper,
                new ClaudeCliProperties(3, "sonnet", "high", "Read Grep Glob", 600L),
                new CommentAnalysisPipelineProperties("sonnet", "high", "haiku", "medium", traceRoot.toString()));
    }

    @Test
    void 분석_생략이면_인용_검사와_답변_작성_없이_끝난다() {
        when(llmClient.runAgent(any(LlmRequest.class))).thenReturn(
                run("{\"intent\":\"\",\"claims\":[],\"verdict\":\"분석 생략 - 감사 인사\",\"reasoning\":\"검증할 주장이 없다\","
                        + "\"comment_summary\":\"\",\"current_approach\":\"\",\"suggested_approach\":\"\"}"));

        CommentAnalysisResult result = analyzer.analyze(context, checkout);

        assertThat(result.isSkipped()).isTrue();
        assertThat(result.getSuggestedReply()).isEmpty();
        assertThat(result.getCitationCheck().getChecked()).isZero();
        verify(llmClient, times(1)).runAgent(any(LlmRequest.class));
    }

    @Test
    void 근거가_맞으면_분석과_답변_작성_두_번만_호출한다() throws IOException {
        when(llmClient.runAgent(any(LlmRequest.class))).thenReturn(
                run(analysis("현 구현 유지 권장 - null이 들어오지 않음", AnalysisClaim.REFUTED, VALID_QUOTE)),
                run("{\"suggested_reply\":\"호출부에서 null을 넘기지 않습니다.\"}"));

        CommentAnalysisResult result = analyzer.analyze(context, checkout);

        assertThat(result.getVerdict()).isEqualTo("현 구현 유지 권장 - null이 들어오지 않음");
        assertThat(result.getSuggestedReply()).isEqualTo("호출부에서 null을 넘기지 않습니다.");
        assertThat(result.getClaims()).extracting(AnalysisClaim::getStatus).containsExactly(AnalysisClaim.REFUTED);
        assertThat(result.getCitationCheck().getChecked()).isEqualTo(1);
        assertThat(result.getCitationCheck().getMismatched()).isZero();
        assertThat(result.getCitationCheck().isFixRequested()).isFalse();
        assertThat(result.getUsage().getCostUsd()).isEqualTo(0.02); // 호출 2회의 사용량 합계

        List<LlmRequest> requests = captureRequests(2);
        assertThat(requests.get(0).getTools()).isEqualTo("Read Grep Glob");
        assertThat(requests.get(0).getModel()).isEqualTo("sonnet");
        // 답변 작성은 도구 없이, 확정된 판정을 입력으로 받는다
        assertThat(requests.get(1).getTools()).isEmpty();
        assertThat(requests.get(1).getModel()).isEqualTo("haiku");
        assertThat(requests.get(1).getUserPrompt()).contains("[확정된 판정]\n현 구현 유지 권장 - null이 들어오지 않음");

        JsonNode summary = objectMapper.readTree(traceRoot.resolve("me_repo/7/555/summary.json").toFile());
        assertThat(summary.path("final_verdict").asText()).startsWith("현 구현 유지 권장");
        assertThat(summary.path("stages")).extracting(JsonNode::toString).hasSize(3); // analyst, citation-check, reply
        assertThat(summary.path("read_files").get(0).asText()).isEqualTo("src/Foo.java");
    }

    @Test
    void 인용이_틀리면_근거_수정을_1회_요청하고_고친_근거를_쓴다() {
        when(llmClient.runAgent(any(LlmRequest.class))).thenReturn(
                run(analysis("제안 채택 권장 - null 검사 없음", AnalysisClaim.CONFIRMED, "return items.length;")),
                run(analysis("제안 채택 권장 - null 검사 없음", AnalysisClaim.CONFIRMED, VALID_QUOTE)),
                run("{\"suggested_reply\":\"null 검사를 추가하겠습니다.\"}"));

        CommentAnalysisResult result = analyzer.analyze(context, checkout);

        assertThat(result.getClaims().get(0).getStatus()).isEqualTo(AnalysisClaim.CONFIRMED);
        assertThat(result.getClaims().get(0).getEvidence()).hasSize(1);
        assertThat(result.getCitationCheck().getMismatched()).isEqualTo(1);
        assertThat(result.getCitationCheck().isFixRequested()).isTrue();
        assertThat(result.getCitationCheck().getRemoved()).isZero();

        List<LlmRequest> requests = captureRequests(3);
        assertThat(requests.get(1).getTools()).isEqualTo("Read Grep Glob"); // 고칠 때도 파일을 다시 읽을 수 있어야 한다
        assertThat(requests.get(1).getUserPrompt())
                .contains("[근거 인용 검사 불일치]", "src/Foo.java:3-3", "인용한 코드가 해당 줄 범위에 없음");
    }

    @Test
    void 수정_후에도_틀린_근거는_빼고_근거가_없는_주장은_확인_불가로_바꾼다() {
        when(llmClient.runAgent(any(LlmRequest.class))).thenReturn(
                run(analysis("제안 채택 권장 - null 검사 없음", AnalysisClaim.CONFIRMED, "return items.length;")),
                run(analysis("제안 채택 권장 - null 검사 없음", AnalysisClaim.CONFIRMED, "return items.count();")),
                run("{\"suggested_reply\":\"확인해 보겠습니다.\"}"));

        CommentAnalysisResult result = analyzer.analyze(context, checkout);

        assertThat(result.getClaims().get(0).getStatus()).isEqualTo(AnalysisClaim.UNVERIFIABLE);
        assertThat(result.getClaims().get(0).getEvidence()).isEmpty();
        assertThat(result.getCitationCheck().getRemoved()).isEqualTo(1);
        verify(llmClient, times(3)).runAgent(any(LlmRequest.class)); // 수정 요청은 1회까지만
    }

    @Test
    void 형식을_어기면_도구_없는_형식_교정을_1회_요청한다() {
        when(llmClient.runAgent(any(LlmRequest.class))).thenReturn(
                run("조사해 보니 현 구조가 맞습니다."),
                run(analysis("현 구현 유지 권장 - null이 들어오지 않음", AnalysisClaim.REFUTED, VALID_QUOTE)),
                run("{\"suggested_reply\":\"현재 구조를 유지하겠습니다.\"}"));

        CommentAnalysisResult result = analyzer.analyze(context, checkout);

        assertThat(result.getVerdict()).startsWith("현 구현 유지 권장");
        List<LlmRequest> requests = captureRequests(3);
        assertThat(requests.get(1).getTools()).isEmpty();
        assertThat(requests.get(1).getUserPrompt()).contains("[형식 오류]", "조사해 보니 현 구조가 맞습니다.");
    }

    @Test
    void 형식_교정도_실패하면_판정을_지어내지_않고_실패한_단계를_알린다() {
        when(llmClient.runAgent(any(LlmRequest.class))).thenReturn(
                run("{\"verdict\":\"현 구现 유지 권장\",\"reasoning\":\"...\"}"),
                run("{\"verdict\":\"현 구现 유지 권장\",\"reasoning\":\"...\"}"));

        assertThatThrownBy(() -> analyzer.analyze(context, checkout))
                .isInstanceOf(AutomationException.class)
                .hasMessageContaining("analyst-reformat");
        verify(llmClient, times(2)).runAgent(any(LlmRequest.class)); // 답변 작성까지 가지 않는다
    }

    @Test
    void 답변_작성이_실패해도_확정된_판정은_버리지_않는다() {
        when(llmClient.runAgent(any(LlmRequest.class)))
                .thenReturn(run(analysis("현 구현 유지 권장 - null이 들어오지 않음", AnalysisClaim.REFUTED, VALID_QUOTE)))
                .thenThrow(new AutomationException(HttpStatus.GATEWAY_TIMEOUT, ErrorCode.AI_API_ERROR, "claude 타임아웃"));

        CommentAnalysisResult result = analyzer.analyze(context, checkout);

        assertThat(result.getVerdict()).startsWith("현 구현 유지 권장");
        assertThat(result.getSuggestedReply()).isEmpty();
    }

    // ---- 묶음 분석 ----

    private final CommentContext other = CommentContext.builder()
            .commentId(556L).eventType("review_comment").repoFullName("me/repo").prNumber(7)
            .prTitle("제목").prBody("본문").prAuthor("author").headSha("abc")
            .filePath("src/Foo.java").line(2).side("RIGHT").filePatch("@@ -1,1 +1,1 @@\n+x")
            .commentAuthor("reviewer").commentBody("메서드 이름이 모호하지 않나요?")
            .build();

    @Test
    void 묶음_분석은_분석을_1회만_호출하고_인용_검사와_답변은_코멘트마다_한다() throws IOException {
        when(llmClient.runAgent(any(LlmRequest.class))).thenReturn(
                run(batch(item(555L, "현 구현 유지 권장 - null이 들어오지 않음", VALID_QUOTE),
                        item(556L, "추가 논의 필요 - 팀 네이밍 규칙 필요", VALID_QUOTE))),
                run("{\"suggested_reply\":\"답변555\"}"),
                run("{\"suggested_reply\":\"답변556\"}"));

        Map<Long, CommentAnalysisResult> results = analyzer.analyzeBatch(Arrays.asList(context, other), checkout);

        assertThat(results).containsOnlyKeys(555L, 556L);
        assertThat(results.get(555L).getVerdict()).startsWith("현 구현 유지 권장");
        assertThat(results.get(556L).getSuggestedReply()).isEqualTo("답변556");
        assertThat(results.get(555L).getCitationCheck().getChecked()).isEqualTo(1);
        // 분석 호출 1회(0.01)를 두 코멘트가 나눠 갖고, 답변 작성(0.01)은 각자 쓴다
        assertThat(results.get(555L).getUsage().getCostUsd()).isEqualTo(0.015);

        List<LlmRequest> requests = captureRequests(3);
        assertThat(requests.get(0).getTools()).isEqualTo("Read Grep Glob");
        assertThat(requests.get(0).getSystemPrompt()).contains("여러 코멘트를 함께 분석할 때");
        assertThat(requests.get(0).getUserPrompt()).contains("코멘트 id=555", "코멘트 id=556");
        assertThat(requests.get(1).getTools()).isEmpty();

        JsonNode batchSummary = objectMapper.readTree(traceRoot.resolve("me_repo/7/batch-555/summary.json").toFile());
        assertThat(batchSummary.path("comment_ids")).extracting(JsonNode::asLong).containsExactly(555L, 556L);
        JsonNode commentSummary = objectMapper.readTree(traceRoot.resolve("me_repo/7/556/summary.json").toFile());
        assertThat(commentSummary.path("batch_trace").asText()).isEqualTo("batch-555");
    }

    @Test
    void 묶음_결과에서_빠진_코멘트는_단건_분석으로_처리한다() throws IOException {
        when(llmClient.runAgent(any(LlmRequest.class))).thenReturn(
                run(batch(item(555L, "현 구현 유지 권장 - null이 들어오지 않음", VALID_QUOTE))),
                run("{\"suggested_reply\":\"답변555\"}"),
                run(analysis("추가 논의 필요 - 팀 네이밍 규칙 필요", AnalysisClaim.UNVERIFIABLE, VALID_QUOTE)),
                run("{\"suggested_reply\":\"답변556\"}"));

        Map<Long, CommentAnalysisResult> results = analyzer.analyzeBatch(Arrays.asList(context, other), checkout);

        assertThat(results).containsOnlyKeys(555L, 556L);
        assertThat(results.get(556L).getVerdict()).startsWith("추가 논의 필요");
        List<LlmRequest> requests = captureRequests(4);
        assertThat(requests.get(2).getUserPrompt()).contains("메서드 이름이 모호하지 않나요?").doesNotContain("코멘트 id=");
        JsonNode summary = objectMapper.readTree(traceRoot.resolve("me_repo/7/556/summary.json").toFile());
        assertThat(summary.path("batch_fallback").asText()).isNotEmpty();
    }

    @Test
    void 묶음_응답이_형식_교정으로도_복구되지_않으면_모든_코멘트를_단건_분석한다() {
        when(llmClient.runAgent(any(LlmRequest.class))).thenReturn(
                run("조사했지만 형식을 잊었습니다."),
                run("여전히 형식이 없습니다."),
                run(analysis("현 구현 유지 권장 - null이 들어오지 않음", AnalysisClaim.REFUTED, VALID_QUOTE)),
                run("{\"suggested_reply\":\"답변555\"}"),
                run(analysis("추가 논의 필요 - 팀 네이밍 규칙 필요", AnalysisClaim.UNVERIFIABLE, VALID_QUOTE)),
                run("{\"suggested_reply\":\"답변556\"}"));

        Map<Long, CommentAnalysisResult> results = analyzer.analyzeBatch(Arrays.asList(context, other), checkout);

        assertThat(results).containsOnlyKeys(555L, 556L);
        List<LlmRequest> requests = captureRequests(6);
        assertThat(requests.get(1).getUserPrompt()).contains("[형식 오류]", "results");
    }

    @Test
    void 묶음_응답의_항목은_따로_검사해_형식을_어긴_항목과_id_없는_항목만_뺀다() {
        String content = "{\"results\":[" + item(555L, "현 구현 유지 권장 - 근거", VALID_QUOTE) + ","
                + item(556L, "아마도 괜찮음", VALID_QUOTE) + ","
                + "{\"verdict\":\"제안 채택 권장 - id 없음\",\"reasoning\":\"r\"}]}";

        Map<Long, CommentAnalysisResult> analyses = analyzer.parseBatchAnalysis(content);

        assertThat(analyses).containsOnlyKeys(555L);
    }

    @Test
    void 묶음_응답에_results_배열이_없으면_형식_오류로_본다() {
        String json = analysis("현 구현 유지 권장 - a", AnalysisClaim.REFUTED, VALID_QUOTE);
        assertThatThrownBy(() -> analyzer.parseBatchAnalysis(json))
                .isInstanceOf(CommentAnalyzer.FormatException.class);
    }

    // ---- 응답에서 JSON 꺼내기 ----

    @Test
    void 코드_펜스나_앞뒤_설명이_붙어도_JSON만_꺼낸다() {
        assertThat(CommentAnalyzer.extractJson("```json\n{\"a\":1}\n```")).isEqualTo("{\"a\":1}");
        assertThat(CommentAnalyzer.extractJson("분석했습니다.\n{\"a\":1}\n이상입니다.")).isEqualTo("{\"a\":1}");
    }

    // 값 안의 코드 블록을 응답을 감싼 펜스로 오인하면 JSON이 잘려 정상 응답이 파싱 실패로 버려진다
    @Test
    void 값_안에_코드_블록이_있어도_JSON을_자르지_않는다() {
        String json = "{\"suggested_approach\":\"```java\\nOptional.ofNullable(x)\\n```\"}";

        assertThat(CommentAnalyzer.extractJson("```json\n" + json + "\n```")).isEqualTo(json);
    }

    private List<LlmRequest> captureRequests(int count) {
        ArgumentCaptor<LlmRequest> captor = ArgumentCaptor.forClass(LlmRequest.class);
        verify(llmClient, times(count)).runAgent(captor.capture());
        return captor.getAllValues();
    }

    private static String batch(String... items) {
        return "{\"results\":[" + String.join(",", items) + "]}";
    }

    private static String item(long commentId, String verdict, String quote) {
        return "{\"comment_id\":" + commentId + "," + analysis(verdict, AnalysisClaim.REFUTED, quote).substring(1);
    }

    private static String analysis(String verdict, String status, String quote) {
        return "{\"intent\":\"버그\",\"claims\":[{\"claim\":\"items가 null이면 예외가 난다\",\"status\":\"" + status + "\","
                + "\"evidence\":[{\"path\":\"src/Foo.java\",\"start_line\":3,\"end_line\":3,"
                + "\"quote\":\"" + quote + "\"}]}],"
                + "\"verdict\":\"" + verdict + "\",\"reasoning\":\"코드를 확인했다\",\"comment_summary\":\"null 우려\","
                + "\"current_approach\":\"size 호출\",\"suggested_approach\":\"null 검사\"}";
    }

    private static LlmResponse run(String content) {
        String raw = "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"name\":\"Read\","
                + "\"input\":{\"file_path\":\"src/Foo.java\"}}]}}";
        return new LlmResponse(content, new LlmUsage(10, 0, 0, 5, 1000, 0.01), 2, raw);
    }
}
