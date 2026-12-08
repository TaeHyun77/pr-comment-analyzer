package com.pr.automation.analysis.comment.analyzer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pr.automation.analysis.comment.dto.CommentContext;
import com.pr.automation.llm.dto.LlmResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@Slf4j
class AnalysisTrace {
    private final ObjectMapper objectMapper;
    private final String name; // PR 디렉터리 아래의 기록 이름 - 코멘트 id 또는 batch-첫 코멘트 id
    private final Path dir; // null이면 기록하지 않음
    private final String checkoutPrefix; // 읽은 파일을 저장소 기준 상대 경로로 남기기 위한 체크아웃 경로
    private final ObjectNode summary;
    private final ArrayNode stages;
    private final Set<String> readFiles = new LinkedHashSet<>();
    private int sequence;

    AnalysisTrace(ObjectMapper objectMapper, String baseDir, CommentContext context, Path checkoutDir) {
        this(objectMapper, baseDir, context, String.valueOf(context.getCommentId()), checkoutDir);
        summary.put("comment_id", context.getCommentId());
    }

    // 묶음 분석 호출의 기록 - 코멘트별 기록은 batch_trace에 이 기록 이름을 남겨 서로 찾아갈 수 있게 한다
    AnalysisTrace(ObjectMapper objectMapper, String baseDir, List<CommentContext> contexts, Path checkoutDir) {
        this(objectMapper, baseDir, contexts.get(0), "batch-" + contexts.get(0).getCommentId(), checkoutDir);
        ArrayNode ids = summary.putArray("comment_ids");
        contexts.forEach(c -> ids.add(c.getCommentId()));
    }

    private AnalysisTrace(ObjectMapper objectMapper, String baseDir, CommentContext context, String name,
                          Path checkoutDir) {
        this.objectMapper = objectMapper;
        this.name = name;
        this.checkoutPrefix = realPath(checkoutDir) + "/";
        this.dir = StringUtils.hasText(baseDir)
                ? Paths.get(baseDir, context.getRepoFullName().replace('/', '_'),
                        String.valueOf(context.getPrNumber()), name)
                : null;
        this.summary = objectMapper.createObjectNode();
        this.stages = summary.putArray("stages");
    }

    String name() {
        return name;
    }

    // CLI 호출 1회 - 원본 stream-json과 사용량을 남기고, 도구 호출에서 읽은 파일을 모은다
    void recordCall(String stage, String model, LlmResponse run) {
        String file = nextFileName(stage, "jsonl");
        write(file, run.getRawOutput());
        collectReadFiles(run.getRawOutput());

        ObjectNode node = stages.addObject();
        node.put("stage", stage);
        node.put("file", file);
        node.put("model", model);
        node.put("num_turns", run.getNumTurns());
        node.put("duration_ms", run.getUsage().getDurationMs());
        node.put("cost_usd", run.getUsage().getCostUsd());
        node.put("total_tokens", run.getUsage().getTotalTokens());
    }

    // LLM 호출이 아닌 단계 (인용 검사 등)의 결과
    void recordData(String stage, Object data) {
        String file = nextFileName(stage, "json");
        try {
            write(file, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(data));
        } catch (IOException e) {
            log.warn("분석 기록 직렬화 실패 stage={}", stage, e);
        }
        stages.addObject().put("stage", stage).put("file", file);
    }

    void put(String key, String value) {
        summary.put(key, value);
    }

    void put(String key, JsonNode value) {
        summary.set(key, value);
    }

    void finish() {
        ArrayNode files = summary.putArray("read_files");
        readFiles.forEach(files::add);
        try {
            write("summary.json", objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(summary));
        } catch (IOException e) {
            log.warn("분석 기록 요약 직렬화 실패", e);
        }
    }

    private String nextFileName(String stage, String extension) {
        return String.format("%02d-%s.%s", ++sequence, stage, extension);
    }

    private void collectReadFiles(String rawOutput) {
        for (String line : rawOutput.split("\n")) {
            if (!line.contains("\"tool_use\"")) {
                continue;
            }
            try {
                for (JsonNode content : objectMapper.readTree(line).path("message").path("content")) {
                    if ("tool_use".equals(content.path("type").asText())
                            && "Read".equals(content.path("name").asText())) {
                        String path = content.path("input").path("file_path").asText();
                        readFiles.add(path.startsWith(checkoutPrefix) ? path.substring(checkoutPrefix.length()) : path);
                    }
                }
            } catch (IOException e) {
                // stream-json 형식이 다른 줄은 요약에서 빠질 뿐 분석에는 영향이 없음
            }
        }
    }

    private static String realPath(Path path) {
        try {
            return path.toRealPath().toString();
        } catch (IOException e) {
            return path.toAbsolutePath().toString();
        }
    }

    private void write(String fileName, String content) {
        if (dir == null) {
            return;
        }
        try {
            Files.createDirectories(dir);
            Files.write(dir.resolve(fileName), content.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.warn("분석 기록 저장 실패 {}", dir.resolve(fileName), e);
        }
    }
}
