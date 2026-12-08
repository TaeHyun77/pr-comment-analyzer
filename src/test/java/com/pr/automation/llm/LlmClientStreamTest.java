package com.pr.automation.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pr.automation.config.properties.ClaudeCliProperties;
import com.pr.automation.llm.dto.LlmRequest;
import com.pr.automation.llm.dto.LlmResponse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 분석기가 쓰는 stream-json 실행 경로 - 실제 CLI 출력 형식(마지막 줄의 result 이벤트)으로 검증
class LlmClientStreamTest {
    private final LlmClient client = new LlmClient(
            new ClaudeCliProperties(3, "sonnet", "high", "Read Grep Glob", 600L), new ObjectMapper());

    @Test
    void 마지막_result_이벤트에서_응답과_사용량을_꺼낸다() throws Exception {
        String stdout = String.join("\n",
                "{\"type\":\"system\",\"subtype\":\"init\"}",
                "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"name\":\"Read\","
                        + "\"input\":{\"file_path\":\"a.txt\"}}]}}",
                "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"num_turns\":2,"
                        + "\"result\":\"{\\\"ok\\\":true}\","
                        + "\"total_cost_usd\":0.01,\"duration_ms\":1500,"
                        + "\"modelUsage\":{\"m\":{\"inputTokens\":10,\"outputTokens\":5}}}");

        LlmResponse run = client.parseStream(stdout);

        assertThat(run.getContent()).isEqualTo("{\"ok\":true}");
        assertThat(run.getNumTurns()).isEqualTo(2);
        assertThat(run.getUsage().getCostUsd()).isEqualTo(0.01);
        assertThat(run.getUsage().getTotalTokens()).isEqualTo(15);
        assertThat(run.getRawOutput()).isEqualTo(stdout); // 실행 기록용 원본을 그대로 보관
    }

    @Test
    void result_이벤트가_없으면_재시도_대상_오류다() {
        assertThatThrownBy(() -> client.parseStream("{\"type\":\"system\",\"subtype\":\"init\"}"))
                .isInstanceOf(LlmClient.ClaudeCliException.class);
    }

    @Test
    void 호출마다_모델과_도구를_지정하고_도구를_비우면_빈_인자로_넘긴다() {
        List<String> command = client.buildStreamCommand(LlmRequest.builder()
                .systemPrompt("지시").model("haiku").effort("medium").tools("").build());

        assertThat(command).containsSequence("--output-format", "stream-json", "--verbose");
        assertThat(command).containsSequence("--model", "haiku", "--effort", "medium", "--tools", "");
        assertThat(command).contains("--safe-mode", "--strict-mcp-config", "--no-session-persistence");
    }
}
