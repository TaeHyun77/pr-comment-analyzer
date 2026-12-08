package com.pr.automation.analysis.comment.analyzer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pr.automation.analysis.comment.dto.AnalysisClaim;
import com.pr.automation.analysis.comment.dto.AnalysisCitationCheck;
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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

// 코멘트 분석부터 근거 검증, 필요시 수정, 답변 작성까지의 흐름을 제어하며, 동일 리뷰의 코멘트는 분석을 묶어 중복 조사를 방지
@Slf4j
@RequiredArgsConstructor
@Component
public class CommentAnalyzer {
    private static final String ANALYST_PROMPT = loadPrompt("prompts/comment-analysis-analyst.md");
    private static final String BATCH_ANALYST_PROMPT = ANALYST_PROMPT + loadPrompt("prompts/comment-analysis-batch.md");
    private static final String REPLY_PROMPT = loadPrompt("prompts/comment-analysis-reply.md");
    private static final String REFORMAT_PROMPT =
            "반드시 한글로 답한다. 주어진 이전 응답을 지정한 JSON 출력 형식으로만 다시 출력한다. 내용을 바꾸거나 지어내지 않는다.";

    static final String ANALYST_FORMAT = "{\"intent\":\"버그|성능|설계|스타일\","
            + "\"claims\":[{\"claim\":\"...\",\"status\":\"확인됨|반박됨|확인 불가\","
            + "\"evidence\":[{\"path\":\"...\",\"start_line\":1,\"end_line\":3,\"quote\":\"...\"}]}],"
            + "\"verdict\":\"...\",\"reasoning\":\"...\","
            + "\"comment_summary\":\"...\",\"current_approach\":\"...\",\"suggested_approach\":\"...\"}\n"
            + "verdict는 \"제안 채택 권장\", \"현 구현 유지 권장\", \"추가 논의 필요\", \"분석 생략\" 중 하나로 시작한다.";
    static final String BATCH_FORMAT = "{\"results\":[{\"comment_id\":123, ...코멘트 1건의 분석 결과}]}\n"
            + "코멘트 1건의 분석 결과는 다음 형식이다.\n" + ANALYST_FORMAT;
    static final String REPLY_FORMAT = "{\"suggested_reply\":\"...\"}";
    private static final List<String> VERDICT_PREFIXES = Arrays.asList(
            "제안 채택 권장", "현 구현 유지 권장", "추가 논의 필요", CommentAnalysisResult.VERDICT_SKIPPED);
    private static final String NO_TOOLS = "";

    private final LlmClient llmClient;
    private final CommentAnalysisPromptBuilder promptBuilder;
    private final ObjectMapper objectMapper;
    private final ClaudeCliProperties cliProperties;
    private final CommentAnalysisPipelineProperties properties;

    public CommentAnalysisResult analyze(CommentContext context, Path checkoutDir) {
        return execute(context, checkoutDir, Execution::run);
    }

    // 동일 리뷰의 코멘트를 묶어 한 번에 분석하고, 누락되거나 형식이 잘못된 코멘트는 단건 분석으로 재처리하여 결과 유실을 방지
    public Map<Long, CommentAnalysisResult> analyzeBatch(List<CommentContext> contexts, Path checkoutDir) {
        BatchAnalysis batch = batchAnalyst(contexts, checkoutDir);
        Map<Long, CommentAnalysisResult> results = new LinkedHashMap<>();
        for (CommentContext context : contexts) {
            CommentAnalysisResult analysis = batch.analyses.get(context.getCommentId());
            try {
                CommentAnalysisResult result = analysis != null
                        ? execute(context, checkoutDir,
                                e -> e.continueFromBatch(analysis, batch.usageShare, batch.traceName))
                        : execute(context, checkoutDir, e -> e.runAsBatchFallback(batch.traceName));
                results.put(context.getCommentId(), result);
            } catch (AutomationException e) {
                log.warn("묶음 분석의 코멘트 처리 실패 comment={}", context.getCommentId(), e);
            }
        }
        return results;
    }

    // 실행 기록과 실패 보고를 단건, 묶음 경로가 함께
    private CommentAnalysisResult execute(CommentContext context, Path checkoutDir,
                                          Function<Execution, CommentAnalysisResult> steps) {
        Execution execution = new Execution(context, checkoutDir,
                new AnalysisTrace(objectMapper, properties.getTraceDir(), context, checkoutDir));
        try {
            CommentAnalysisResult result = steps.apply(execution);
            execution.trace.put("final_verdict", result.getVerdict());
            return result;
        } catch (RuntimeException e) {
            // 판정을 지어내지 않고 실패한 단계를 남긴다 - 호출한 쪽은 "추가 논의 필요"가 아닌 분석 실패로 알린다
            execution.trace.put("failed_stage", execution.stage);
            execution.trace.put("failure", String.valueOf(e.getMessage()));
            String detail = "분석 실패(단계: " + execution.stage + "): " + e.getMessage();
            // CLI 실행 실패·타임아웃은 원래 오류 코드를 유지하고, 출력 형식 위반만 파싱 오류로 분류한다
            if (e instanceof AutomationException) {
                AutomationException cause = (AutomationException) e;
                throw new AutomationException(cause.getStatus(), cause.getErrorCode(), detail, e);
            }
            throw new AutomationException(HttpStatus.BAD_GATEWAY, ErrorCode.AI_RESPONSE_PARSE_ERROR, detail, e);
        } finally {
            execution.trace.finish();
        }
    }

    // 묶음 분석 호출 - 실패해도 예외를 던지지 않고 빈 결과를 돌려줘, 모든 코멘트가 단건 분석으로 넘어가게 함
    private BatchAnalysis batchAnalyst(List<CommentContext> contexts, Path checkoutDir) {
        AnalysisTrace trace = new AnalysisTrace(objectMapper, properties.getTraceDir(), contexts, checkoutDir);
        LlmUsage usage = LlmUsage.zero();
        Map<Long, CommentAnalysisResult> analyses = new HashMap<>();
        try {
            LlmResponse run = call("batch-analyst", BATCH_ANALYST_PROMPT, promptBuilder.buildBatch(contexts),
                    properties.getAnalystModel(), properties.getAnalystEffort(), cliProperties.getAllowedTools(),
                    checkoutDir, trace);
            usage = usage.add(run.getUsage());
            try {
                analyses = parseBatchAnalysis(run.getContent());
            } catch (FormatException e) {
                LlmResponse retried = call("batch-analyst-reformat", REFORMAT_PROMPT,
                        promptBuilder.buildReformat(run.getContent(), e.getMessage(), BATCH_FORMAT),
                        properties.getUtilityModel(), properties.getUtilityEffort(), NO_TOOLS, checkoutDir, trace);
                usage = usage.add(retried.getUsage());
                analyses = parseBatchAnalysis(retried.getContent());
            }
        } catch (RuntimeException e) {
            log.warn("묶음 분석 실패, 코멘트 {}건을 단건 분석으로 처리", contexts.size(), e);
            trace.put("failure", String.valueOf(e.getMessage()));
        } finally {
            trace.put("analyzed", objectMapper.valueToTree(analyses.keySet()));
            trace.finish();
        }
        // 호출 1회를 여러 코멘트가 함께 썼으므로, 코멘트별 사용량을 합하면 호출 전체가 되도록 균등하게 나눔
        return new BatchAnalysis(analyses, usage.divide(contexts.size()), trace.name());
    }

    // results 배열 자체가 없으면 형식 교정 대상이고, 개별 항목이 형식을 어기면 그 코멘트만 결과에서 빼 단건 분석으로 넘김
    Map<Long, CommentAnalysisResult> parseBatchAnalysis(String content) {
        JsonNode items = readJson(content, JsonNode.class).path("results");
        if (!items.isArray()) {
            throw new FormatException("results 배열이 없음");
        }
        Map<Long, CommentAnalysisResult> analyses = new HashMap<>();
        for (JsonNode item : items) {
            // 어느 코멘트의 결과인지 알 수 없는 항목을 아무 코멘트에나 붙이면 엉뚱한 판정이 저장
            long commentId = item.path("comment_id").asLong(0L);
            if (commentId == 0L || analyses.containsKey(commentId)) {
                continue;
            }
            try {
                analyses.put(commentId, validate(objectMapper.treeToValue(item, CommentAnalysisResult.class)));
            } catch (JsonProcessingException | FormatException e) {
                log.warn("묶음 분석 결과 형식 오류, 단건 분석으로 처리 comment={}: {}", commentId, e.getMessage());
            }
        }
        return analyses;
    }

    private LlmResponse call(String stageName, String systemPrompt, String userPrompt, String model, String effort,
                             String tools, Path checkoutDir, AnalysisTrace trace) {
        LlmResponse run = llmClient.runAgent(LlmRequest.builder()
                .systemPrompt(systemPrompt).userPrompt(userPrompt).workingDir(checkoutDir)
                .model(model).effort(effort).tools(tools)
                .build());
        trace.recordCall(stageName, model, run);
        return run;
    }

    // 코멘트 1건의 처리 상태 - 현재 단계(실패 보고용), 누적 사용량, 실행 기록
    private class Execution {
        private final CommentContext context;
        private final Path checkoutDir;
        private final AnalysisTrace trace;
        private String stage = "analyst";
        private LlmUsage usage = LlmUsage.zero();

        Execution(CommentContext context, Path checkoutDir, AnalysisTrace trace) {
            this.context = context;
            this.checkoutDir = checkoutDir;
            this.trace = trace;
        }

        CommentAnalysisResult run() {
            return verifyAndReply(analyst(promptBuilder.buildInitial(context), "analyst"));
        }

        // 묶음 분석에서 이 코멘트의 결과를 받은 경우 - 분석 호출의 몫만 사용량에 더하고 인용 검사부터 이어 간다
        CommentAnalysisResult continueFromBatch(CommentAnalysisResult analysis, LlmUsage usageShare,
                                                String batchTrace) {
            trace.put("batch_trace", batchTrace);
            usage = usage.add(usageShare);
            return verifyAndReply(analysis);
        }

        CommentAnalysisResult runAsBatchFallback(String batchTrace) {
            trace.put("batch_trace", batchTrace);
            trace.put("batch_fallback", "묶음 분석 결과에 이 코멘트가 없거나 형식이 맞지 않아 단건 분석");
            return run();
        }

        private CommentAnalysisResult verifyAndReply(CommentAnalysisResult analysis) {
            trace.put("analyst_verdict", analysis.getVerdict());
            if (analysis.isSkipped()) {
                return finish(analysis.toBuilder().claims(new ArrayList<>()).suggestedReply(""),
                        new AnalysisCitationCheck(0, 0, false, 0));
            }

            stage = "citation-check";
            List<AnalysisClaim> claims = analysis.getClaims();
            int checked = AnalysisCitationChecker.countEvidence(claims);
            List<AnalysisCitationChecker.Mismatch> mismatches = AnalysisCitationChecker.check(checkoutDir, claims);
            trace.recordData("citation-check", describe(mismatches));
            AnalysisCitationCheck citation = new AnalysisCitationCheck(checked, mismatches.size(), false, 0);

            if (!mismatches.isEmpty()) {
                analysis = fixCitations(analysis, mismatches);
                List<AnalysisCitationChecker.Mismatch> remaining =
                        AnalysisCitationChecker.check(checkoutDir, analysis.getClaims());
                trace.recordData("citation-recheck", describe(remaining));
                analysis = analysis.toBuilder()
                        .claims(AnalysisCitationChecker.removeMismatched(analysis.getClaims(), remaining))
                        .build();
                citation = new AnalysisCitationCheck(checked, mismatches.size(), true, remaining.size());
            }

            stage = "reply";
            String reply = reply(analysis);
            return finish(analysis.toBuilder().suggestedReply(reply), citation);
        }

        // 근거 수정 요청 1회 - 수정 호출이 실패해도 처음 분석은 유효하므로, 그 결과에서 틀린 근거만 빼도록 처음 결과를 돌려준다
        private CommentAnalysisResult fixCitations(CommentAnalysisResult analysis,
                                                   List<AnalysisCitationChecker.Mismatch> mismatches) {
            try {
                CommentAnalysisResult fixed = analyst(
                        promptBuilder.buildCitationFix(context, toJson(analysis), describe(mismatches)),
                        "analyst-fix");
                trace.put("verdict_after_fix", fixed.getVerdict());
                return fixed;
            } catch (RuntimeException e) {
                log.warn("근거 수정 요청 실패, 처음 분석에서 틀린 근거만 뺌 comment={}", context.getCommentId(), e);
                trace.put("fix_failure", String.valueOf(e.getMessage()));
                return analysis;
            }
        }

        private CommentAnalysisResult finish(CommentAnalysisResult.CommentAnalysisResultBuilder builder,
                                             AnalysisCitationCheck citation) {
            trace.put("citation_check", objectMapper.valueToTree(citation));
            return builder.citationCheck(citation).usage(usage).build();
        }

        // Analyst 호출 - 형식을 어기면 내용은 두고 형식만 고치는 호출을 1회 더 한다
        private CommentAnalysisResult analyst(String userPrompt, String stageName) {
            stage = stageName;
            LlmResponse run = call(stageName, ANALYST_PROMPT, userPrompt, properties.getAnalystModel(),
                    properties.getAnalystEffort(), cliProperties.getAllowedTools());
            try {
                return parseAnalysis(run.getContent());
            } catch (FormatException e) {
                stage = stageName + "-reformat";
                LlmResponse retried = reformat(stage, run.getContent(), e.getMessage(), ANALYST_FORMAT);
                return parseAnalysis(retried.getContent());
            }
        }

        // 답변 작성은 판정이 확정된 뒤의 부가 단계라, 실패해도 판정은 버리지 않고 답변만 비운다
        private String reply(CommentAnalysisResult analysis) {
            try {
                String userPrompt = promptBuilder.buildReply(context, analysis.getVerdict(), analysis.getReasoning(),
                        toJson(analysis.getClaims()));
                LlmResponse run = call("reply", REPLY_PROMPT, userPrompt, properties.getUtilityModel(),
                        properties.getUtilityEffort(), NO_TOOLS);
                try {
                    return parseReply(run.getContent());
                } catch (FormatException e) {
                    return parseReply(reformat("reply-reformat", run.getContent(), e.getMessage(), REPLY_FORMAT)
                            .getContent());
                }
            } catch (RuntimeException e) {
                log.warn("답변 초안 작성 실패 comment={}", context.getCommentId(), e);
                trace.put("reply_failure", String.valueOf(e.getMessage()));
                return "";
            }
        }

        private LlmResponse reformat(String stageName, String rawOutput, String error, String format) {
            return call(stageName, REFORMAT_PROMPT, promptBuilder.buildReformat(rawOutput, error, format),
                    properties.getUtilityModel(), properties.getUtilityEffort(), NO_TOOLS);
        }

        private LlmResponse call(String stageName, String systemPrompt, String userPrompt, String model, String effort,
                                 String tools) {
            LlmResponse run = CommentAnalyzer.this.call(stageName, systemPrompt, userPrompt, model, effort, tools,
                    checkoutDir, trace);
            usage = usage.add(run.getUsage());
            return run;
        }
    }

    CommentAnalysisResult parseAnalysis(String content) {
        return validate(readJson(content, CommentAnalysisResult.class));
    }

    private static CommentAnalysisResult validate(CommentAnalysisResult result) {
        String verdict = result.getVerdict() == null ? "" : result.getVerdict().trim();
        if (VERDICT_PREFIXES.stream().noneMatch(verdict::startsWith)) {
            throw new FormatException("verdict가 정해진 판정 문구로 시작하지 않음: " + abbreviate(verdict, 40));
        }
        if (!StringUtils.hasText(result.getReasoning())) {
            throw new FormatException("reasoning이 비어 있음");
        }
        List<AnalysisClaim> claims = result.getClaims() == null ? new ArrayList<>() : result.getClaims();
        for (AnalysisClaim claim : claims) {
            if (!StringUtils.hasText(claim.getClaim()) || !claim.hasValidStatus()) {
                throw new FormatException("주장의 내용이 비었거나 status가 확인됨/반박됨/확인 불가가 아님");
            }
        }
        return result.toBuilder()
                .verdict(verdict)
                .claims(AnalysisCitationChecker.removeMismatched(claims, new ArrayList<>()))
                .build();
    }

    String parseReply(String content) {
        String reply = readJson(content, ReplyOutput.class).suggestedReply;
        if (!StringUtils.hasText(reply)) {
            throw new FormatException("suggested_reply가 비어 있음");
        }
        return reply;
    }

    private <T> T readJson(String content, Class<T> type) {
        if (!StringUtils.hasText(content)) {
            throw new FormatException("빈 응답");
        }
        try {
            return objectMapper.readValue(extractJson(content), type);
        } catch (JsonProcessingException e) {
            throw new FormatException("JSON 파싱 실패: " + e.getOriginalMessage());
        }
    }

    // 응답 앞뒤의 설명이나 코드 펜스를 걷어 낸다 - 값 안의 코드 블록을 펜스로 오인해 자르지 않도록 첫 '{'와 마지막 '}' 사이를 쓴다
    static String extractJson(String content) {
        int start = content.indexOf('{');
        int end = content.lastIndexOf('}');
        return (start >= 0 && end > start) ? content.substring(start, end + 1) : content.trim();
    }

    private static List<String> describe(List<AnalysisCitationChecker.Mismatch> mismatches) {
        List<String> lines = new ArrayList<>();
        for (AnalysisCitationChecker.Mismatch m : mismatches) {
            lines.add("claims[" + m.getClaimIndex() + "].evidence[" + m.getEvidenceIndex() + "] "
                    + m.getEvidence().getPath() + ":" + m.getEvidence().getStartLine()
                    + "-" + m.getEvidence().getEndLine()
                    + " - " + m.getReason());
        }
        return lines;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("분석 결과 직렬화 실패", e);
        }
    }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static String loadPrompt(String classpathLocation) {
        try (InputStream in = CommentAnalyzer.class.getClassLoader().getResourceAsStream(classpathLocation)) {
            if (in == null) {
                throw new IllegalStateException("프롬프트 리소스를 찾을 수 없음: " + classpathLocation);
            }
            return StreamUtils.copyToString(in, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("프롬프트 로딩 실패: " + classpathLocation, e);
        }
    }

    // 묶음 분석 호출의 결과 - 코멘트별 분석, 코멘트 1건이 나눠 가질 사용량, 실행 기록 위치
    private static class BatchAnalysis {
        private final Map<Long, CommentAnalysisResult> analyses;
        private final LlmUsage usageShare;
        private final String traceName;

        private BatchAnalysis(Map<Long, CommentAnalysisResult> analyses, LlmUsage usageShare, String traceName) {
            this.analyses = analyses;
            this.usageShare = usageShare;
            this.traceName = traceName;
        }
    }

    // 출력 형식 위반 - 형식 교정 호출로 1회 복구를 시도한다
    static class FormatException extends RuntimeException {
        FormatException(String message) {
            super(message);
        }
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private static class ReplyOutput {
        @com.fasterxml.jackson.annotation.JsonProperty("suggested_reply")
        private String suggestedReply;
    }
}
