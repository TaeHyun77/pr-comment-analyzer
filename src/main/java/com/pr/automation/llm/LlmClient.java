package com.pr.automation.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pr.automation.llm.dto.LlmRequest;
import com.pr.automation.llm.dto.LlmResponse;
import com.pr.automation.llm.dto.LlmUsage;
import com.pr.automation.error.AutomationException;
import com.pr.automation.error.ErrorCode;
import com.pr.automation.config.properties.ClaudeCliProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

@Slf4j
@RequiredArgsConstructor
@Component
public class LlmClient {
    private static final long INITIAL_BACKOFF_MS = 1000L;
    private static final long STREAM_DRAIN_TIMEOUT_MS = 3_000L; // 프로세스 종료 후 남은 출력을 다 읽을 때까지의 대기 상한

    private static final List<String> NATIVE_ISOLATION_FLAGS = Collections.unmodifiableList(Arrays.asList(
            "--safe-mode",
            "--strict-mcp-config",
            "--no-session-persistence"));

    // 시스템 프롬프트가 비어 있어도 CLI 기본 프롬프트로 되돌아가지 않게 하는 최소 대체값
    private static final String FALLBACK_SYSTEM_PROMPT = "조사를 마치면 JSON으로만 응답한다.";

    private final ClaudeCliProperties properties;
    private final ObjectMapper objectMapper;

    public LlmResponse runAgent(String systemPrompt, String userPrompt, Path workingDir) {
        return withRetry(() -> execute(systemPrompt, userPrompt, workingDir));
    }

    // 분석 단계마다 모델과 도구가 달라 호출 단위로 받고, 실행 기록을 남기도록 stream-json 원본을 함께 반환
    public LlmResponse runAgent(LlmRequest request) {
        return withRetry(() -> executeStream(request));
    }

    private <T> T withRetry(CliCall<T> call) {
        int attempt = 0;
        long backoffMillis = INITIAL_BACKOFF_MS;
        int maxAttempts = properties.getMaxAttempts();

        while (attempt < maxAttempts) {
            try {
                return call.run();
            } catch (ClaudeCliException e) {
                backoffMillis = handleRetry(++attempt, backoffMillis, e.getMessage(), e);
            }
        }
        throw new AutomationException(HttpStatus.BAD_GATEWAY, ErrorCode.AI_API_ERROR, "알 수 없는 오류로 claude 호출 실패");
    }

    // 체크아웃 디렉터리를 작업 경로로 삼아 CLI가 직접 파일을 탐색하게 합니다.
    protected LlmResponse execute(String systemPrompt, String prompt, Path workingDir) throws ClaudeCliException {
        String stdout = runProcess(buildNativeCommand(systemPrompt), prompt, workingDir);
        return extractResult(stdout, stdout);
    }

    protected LlmResponse executeStream(LlmRequest request) throws ClaudeCliException {
        String stdout = runProcess(buildStreamCommand(request), request.getUserPrompt(), request.getWorkingDir());
        return parseStream(stdout);
    }

    // stream-json의 마지막 result 이벤트는 --output-format json의 단일 출력과 필드가 같아 기존 파싱을 그대로 쓴다
    LlmResponse parseStream(String stdout) throws ClaudeCliException {
        String resultLine = null;
        for (String line : stdout.split("\n")) {
            if (line.contains("\"type\":\"result\"")) {
                resultLine = line;
            }
        }
        if (resultLine == null) {
            throw new ClaudeCliException("stream-json 출력에 result 이벤트 없음: " + abbreviate(stdout, 200));
        }
        return extractResult(resultLine, stdout);
    }

    private String runProcess(List<String> command, String prompt, Path workingDir) throws ClaudeCliException {
        Path tempFile = null;
        try {
            tempFile = Files.createTempFile("pr-analyzer-", ".txt");
            Files.write(tempFile, prompt.getBytes(StandardCharsets.UTF_8));

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.directory(workingDir.toFile());
            pb.redirectInput(tempFile.toFile());
            removeApiBillingEnv(pb.environment());

            Process process = pb.start();

            AtomicReference<String> stdoutRef = new AtomicReference<>("");
            AtomicReference<IOException> stdoutErrorRef = new AtomicReference<>();
            Thread stdoutReader = new Thread(() -> {
                try {
                    stdoutRef.set(readStream(process.getInputStream()));
                } catch (IOException e) {
                    stdoutErrorRef.set(e);
                }
            }, "claude-stdout");

            // stderr는 파이프 버퍼 초과 시 프로세스가 블록되지 않도록 소비만 함
            Thread stderrReader = new Thread(() -> {
                try {
                    readStream(process.getErrorStream());
                } catch (IOException ignored) {
                    // stderr는 파이프 버퍼가 차서 프로세스가 멈추지 않도록 비우기만 하므로 읽기 실패는 무시한다
                }
            }, "claude-stderr");

            // 강제 종료 후에도 남은 자식 프로세스가 파이프를 쥐고 있으면 리더가 끝나지 않으므로 JVM 종료를 막지 않게 함
            stdoutReader.setDaemon(true);
            stderrReader.setDaemon(true);
            stdoutReader.start();
            stderrReader.start();

            if (!process.waitFor(properties.getTimeoutSeconds(), TimeUnit.SECONDS)) {
                process.destroyForcibly();
                // 재시도하면 스레드를 (시도 횟수 × 타임아웃)만큼 붙잡게 되므로 재시도 대상(ClaudeCliException)에서 제외
                throw new AutomationException(HttpStatus.GATEWAY_TIMEOUT, ErrorCode.AI_API_ERROR,
                        "claude 타임아웃(" + properties.getTimeoutSeconds() + "초)");
            }
            stdoutReader.join(STREAM_DRAIN_TIMEOUT_MS);
            stderrReader.join(STREAM_DRAIN_TIMEOUT_MS);

            if (stdoutErrorRef.get() != null) {
                throw new ClaudeCliException("stdout 읽기 실패: " + stdoutErrorRef.get().getMessage(),
                        stdoutErrorRef.get());
            }
            if (stdoutReader.isAlive()) {
                throw new ClaudeCliException("프로세스 종료 후에도 stdout 읽기가 끝나지 않음");
            }

            int exitCode = process.exitValue();
            String stdout = stdoutRef.get();

            if (exitCode != 0) {
                log.error("claude 종료 코드={} 출력={}", exitCode, abbreviate(stdout, 300));
                throw new ClaudeCliException("claude 종료 코드=" + exitCode);
            }

            return stdout;

        } catch (ClaudeCliException e) {
            throw e;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new ClaudeCliException("subprocess 실행 실패: " + e.getMessage(), e);
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (IOException ignored) {
                    // 임시 prompt 파일 삭제 실패는 분석 결과에 영향이 없어 무시한다
                }
            }
        }
    }

    // ANTHROPIC_API_KEY가 있으면 CLI가 로그인된 구독 계정보다 이 키를 우선 써서 API 요금이 청구된다
    // 서버 .env에 키가 실수로 들어가도 항상 구독 사용량으로 동작하도록 자식 프로세스 환경에서 제거
    static void removeApiBillingEnv(Map<String, String> env) {
        env.remove("ANTHROPIC_API_KEY");
    }

    List<String> buildNativeCommand(String systemPrompt) {
        List<String> command = new ArrayList<>(Arrays.asList(
                "claude", "-p", "--output-format", "json",
                "--model", properties.getModel(),
                "--effort", properties.getEffort(),
                "--tools", properties.getAllowedTools()));
        command.addAll(NATIVE_ISOLATION_FLAGS);
        command.add("--system-prompt");
        command.add(StringUtils.hasText(systemPrompt) ? systemPrompt : FALLBACK_SYSTEM_PROMPT);
        return command;
    }

    List<String> buildStreamCommand(LlmRequest request) {
        List<String> command = new ArrayList<>(Arrays.asList(
                "claude", "-p", "--output-format", "stream-json", "--verbose",
                "--model", request.getModel(),
                "--effort", request.getEffort(),
                "--tools", request.getTools() == null ? "" : request.getTools()));
        command.addAll(NATIVE_ISOLATION_FLAGS);
        command.add("--system-prompt");
        command.add(StringUtils.hasText(request.getSystemPrompt())
                ? request.getSystemPrompt()
                : FALLBACK_SYSTEM_PROMPT);
        return command;
    }

    // resultJson은 --output-format json의 단일 출력 또는 stream-json의 result 이벤트, rawOutput은 실행 기록용 원본 전체
    LlmResponse extractResult(String resultJson, String rawOutput) throws ClaudeCliException {
        try {
            JsonNode node = objectMapper.readTree(resultJson);
            if (node.has("is_error") && node.get("is_error").asBoolean()) {
                String msg = node.has("result") ? node.get("result").asText() : "알 수 없음";
                throw new ClaudeCliException("claude 오류 응답: " + msg);
            }
            if (node.has("result")) {
                return new LlmResponse(node.get("result").asText(), toUsage(node), node.path("num_turns").asInt(0),
                        rawOutput);
            }
            throw new ClaudeCliException("claude 응답에 result 없음: " + abbreviate(resultJson, 200));
        } catch (JsonProcessingException e) {
            log.warn("claude 출력 JSON 파싱 실패, raw 출력 사용. 출력={}", abbreviate(resultJson, 200));
            return new LlmResponse(resultJson, LlmUsage.zero(), 0, rawOutput);
        }
    }

    private static LlmUsage toUsage(JsonNode node) {
        long input = 0L;
        long cacheCreation = 0L;
        long cacheRead = 0L;
        long output = 0L;

        JsonNode modelUsage = node.get("modelUsage");
        if (modelUsage != null && modelUsage.isObject() && modelUsage.size() > 0) {
            for (JsonNode m : modelUsage) {
                input += m.path("inputTokens").asLong(0L);
                cacheCreation += m.path("cacheCreationInputTokens").asLong(0L);
                cacheRead += m.path("cacheReadInputTokens").asLong(0L);
                output += m.path("outputTokens").asLong(0L);
            }
        } else {
            // modelUsage가 없는 응답 형태를 대비한 폴백 (주 모델 사용량만 확보)
            JsonNode usage = node.path("usage");
            input = usage.path("input_tokens").asLong(0L);
            cacheCreation = usage.path("cache_creation_input_tokens").asLong(0L);
            cacheRead = usage.path("cache_read_input_tokens").asLong(0L);
            output = usage.path("output_tokens").asLong(0L);
        }

        return new LlmUsage(input, cacheCreation, cacheRead, output,
                node.path("duration_ms").asLong(0L),
                node.path("total_cost_usd").asDouble(0.0));
    }

    // ---- 응답 파싱 및 재시도 ----

    private long handleRetry(int attempt, long currentBackoff, String causeMsg, Exception e) {
        int maxAttempts = properties.getMaxAttempts();
        if (attempt >= maxAttempts) {
            throw new AutomationException(HttpStatus.BAD_GATEWAY, ErrorCode.AI_API_ERROR,
                    "claude 재시도 횟수 초과: " + causeMsg, e);
        }
        log.warn("claude 호출 실패: {}, 최대 {}ms 내외 대기 후 재시도 ({}/{})", causeMsg, currentBackoff, attempt, maxAttempts);
        sleepWithFullJitter(currentBackoff);
        return currentBackoff * 2;
    }

    protected void sleepWithFullJitter(long maxMillis) {
        try {
            long jitter = ThreadLocalRandom.current().nextLong(maxMillis + 1);
            Thread.sleep(jitter);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new AutomationException(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCode.AI_API_ERROR,
                    "재시도 대기 중 인터럽트 발생");
        }
    }

    // ---- 유틸 ----

    private static String readStream(InputStream is) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString().trim();
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "(없음)";
        }
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    @FunctionalInterface
    private interface CliCall<T> {
        T run() throws ClaudeCliException;
    }

    // 서브프로세스 실행 실패를 나타내는 내부 예외
    static class ClaudeCliException extends Exception {
        ClaudeCliException(String message) {
            super(message);
        }

        ClaudeCliException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
