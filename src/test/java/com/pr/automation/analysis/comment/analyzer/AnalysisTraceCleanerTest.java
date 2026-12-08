package com.pr.automation.analysis.comment.analyzer;

import com.pr.automation.config.properties.CommentAnalysisPipelineProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.scheduling.annotation.Scheduled;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class AnalysisTraceCleanerTest {
    private static final Instant NOW = Instant.parse("2026-12-05T15:00:00Z");

    @TempDir
    Path root;

    @Test
    void 보관_기간이_지난_파일과_비게_된_디렉터리를_지운다() throws IOException {
        Path oldComment = root.resolve("owner_repo/1/100");
        write(oldComment.resolve("01-analyst.jsonl"), NOW.minus(Duration.ofDays(8)));
        write(oldComment.resolve("summary.json"), NOW.minus(Duration.ofDays(8)));

        AnalysisTraceCleaner.deleteOlderThan(root, NOW.minus(AnalysisTraceCleaner.RETENTION));

        assertThat(root.resolve("owner_repo")).doesNotExist();
        assertThat(root).exists();
    }

    @Test
    void 보관_기간_이내의_기록은_남긴다() throws IOException {
        Path recent = root.resolve("owner_repo/1/200/summary.json");
        Path old = root.resolve("owner_repo/2/300/summary.json");
        write(recent, NOW.minus(Duration.ofDays(6)));
        write(old, NOW.minus(Duration.ofDays(8)));

        AnalysisTraceCleaner.deleteOlderThan(root, NOW.minus(AnalysisTraceCleaner.RETENTION));

        assertThat(recent).exists();
        assertThat(root.resolve("owner_repo/2")).doesNotExist();
    }

    @Test
    void 기록_디렉터리가_없거나_설정이_비어_있으면_아무것도_하지_않는다() {
        AnalysisTraceCleaner.deleteOlderThan(root.resolve("missing"), NOW);

        new AnalysisTraceCleaner(new CommentAnalysisPipelineProperties(null, null, null, null, "")).cleanUp();

        assertThat(root.resolve("missing")).doesNotExist();
    }

    @Test
    void 매일_한국_시간_자정에_실행된다() throws NoSuchMethodException {
        Scheduled scheduled = AnalysisTraceCleaner.class.getMethod("cleanUp").getAnnotation(Scheduled.class);

        assertThat(scheduled.cron()).isEqualTo("0 0 0 * * *");
        assertThat(scheduled.zone()).isEqualTo("Asia/Seoul");
    }

    private static void write(Path file, Instant modifiedAt) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, "{}".getBytes());
        Files.setLastModifiedTime(file, FileTime.from(modifiedAt));
    }
}
