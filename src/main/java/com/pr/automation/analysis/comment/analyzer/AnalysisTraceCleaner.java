package com.pr.automation.analysis.comment.analyzer;

import com.pr.automation.config.properties.CommentAnalysisPipelineProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// 보관 기간이 지난 분석 기록을 삭제하여 분석 대상 저장소의 소스 코드가 서버에 계속 남지 않도록 함
@Slf4j
@RequiredArgsConstructor
@Component
public class AnalysisTraceCleaner {
    static final Duration RETENTION = Duration.ofDays(7);
    private final CommentAnalysisPipelineProperties properties;

    @Scheduled(cron = "0 0 0 * * *", zone = "Asia/Seoul")
    public void cleanUp() {
        if (!StringUtils.hasText(properties.getTraceDir())) {
            return;
        }
        deleteOlderThan(Paths.get(properties.getTraceDir()), Instant.now().minus(RETENTION));
    }

    // 수정 시각이 cutoff 이전인 파일을 지우고, 이로 인해 비게 된 하위 디렉터리를 정리
    static void deleteOlderThan(Path root, Instant cutoff) {
        if (!Files.isDirectory(root)) {
            return;
        }
        int deleted = 0;
        for (Path file : list(root, Files::isRegularFile)) {
            try {
                if (Files.getLastModifiedTime(file).toInstant().isBefore(cutoff)) {
                    Files.delete(file);
                    deleted++;
                }
            } catch (IOException e) {
                log.warn("분석 기록 삭제 실패 {}", file, e);
            }
        }

        // 깊은 경로부터 지워야 코멘트 → PR → 저장소 디렉터리 순으로 빈 디렉터리가 정리된다
        List<Path> dirs = list(root, Files::isDirectory);
        dirs.sort(Comparator.comparingInt(Path::getNameCount).reversed());
        for (Path dir : dirs) {
            if (dir.equals(root)) {
                continue;
            }
            try (Stream<Path> children = Files.list(dir)) {
                if (!children.findAny().isPresent()) {
                    Files.delete(dir);
                }
            } catch (IOException e) {
                log.warn("분석 기록 디렉터리 정리 실패 {}", dir, e);
            }
        }
        log.info("분석 기록 정리 완료 - 삭제한 파일 {}개, 기준 시각 {}", deleted, cutoff);
    }

    private static List<Path> list(Path root, Predicate<Path> filter) {
        try (Stream<Path> paths = Files.walk(root)) {
            return paths.filter(filter).collect(Collectors.toList());
        } catch (IOException e) {
            log.warn("분석 기록 디렉터리 탐색 실패 {}", root, e);
            return new ArrayList<>();
        }
    }
}
