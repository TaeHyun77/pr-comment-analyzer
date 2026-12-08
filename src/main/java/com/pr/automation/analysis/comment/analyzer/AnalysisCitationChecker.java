package com.pr.automation.analysis.comment.analyzer;

import com.pr.automation.analysis.comment.dto.AnalysisClaim;
import com.pr.automation.analysis.comment.dto.AnalysisEvidence;
import lombok.AllArgsConstructor;
import lombok.Getter;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

// 실제 저장소의 코드와 인용문을 대조하여 AI가 잘못된 코드를 근거로 제시했는지 검증
public final class AnalysisCitationChecker {
    static final int MAX_RANGE_LINES = 30; // 범위를 넓게 잡아 아무 인용이나 통과시키는 것을 막는 상한

    private AnalysisCitationChecker() {}

    public static List<Mismatch> check(Path checkoutDir, List<AnalysisClaim> claims) {
        List<Mismatch> mismatches = new ArrayList<>();
        for (int c = 0; c < claims.size(); c++) {
            List<AnalysisEvidence> evidence = claims.get(c).getEvidence();
            if (evidence == null) {
                continue;
            }
            for (int e = 0; e < evidence.size(); e++) {
                String reason = verify(checkoutDir, evidence.get(e));
                if (reason != null) {
                    mismatches.add(new Mismatch(c, e, evidence.get(e), reason));
                }
            }
        }
        return mismatches;
    }

    // 불일치한 근거를 빼고, 근거가 모두 빠진 주장은 확인 불가로 바꾼다
    public static List<AnalysisClaim> removeMismatched(List<AnalysisClaim> claims, List<Mismatch> mismatches) {
        List<AnalysisClaim> result = new ArrayList<>();
        for (int c = 0; c < claims.size(); c++) {
            AnalysisClaim claim = claims.get(c);
            if (claim.getEvidence() == null) {
                result.add(claim.withEvidence(new ArrayList<>()));
                continue;
            }
            List<AnalysisEvidence> kept = new ArrayList<>();
            for (int e = 0; e < claim.getEvidence().size(); e++) {
                if (!isMismatched(mismatches, c, e)) {
                    kept.add(claim.getEvidence().get(e));
                }
            }
            result.add(claim.withEvidence(kept));
        }
        return result;
    }

    public static int countEvidence(List<AnalysisClaim> claims) {
        int count = 0;
        for (AnalysisClaim claim : claims) {
            count += claim.getEvidence() == null ? 0 : claim.getEvidence().size();
        }
        return count;
    }

    private static boolean isMismatched(List<Mismatch> mismatches, int claimIndex, int evidenceIndex) {
        for (Mismatch m : mismatches) {
            if (m.getClaimIndex() == claimIndex && m.getEvidenceIndex() == evidenceIndex) {
                return true;
            }
        }
        return false;
    }

    // 일치하면 null, 아니면 불일치 사유
    private static String verify(Path checkoutDir, AnalysisEvidence evidence) {
        if (!StringUtils.hasText(evidence.getPath()) || !StringUtils.hasText(evidence.getQuote())) {
            return "경로나 인용이 비어 있음";
        }
        if (evidence.getStartLine() < 1 || evidence.getEndLine() < evidence.getStartLine()) {
            return "줄 범위가 잘못됨";
        }
        if (evidence.getEndLine() - evidence.getStartLine() + 1 > MAX_RANGE_LINES) {
            return "줄 범위가 " + MAX_RANGE_LINES + "줄을 넘음";
        }

        Path file = resolveInside(checkoutDir, evidence.getPath());
        if (file == null) {
            return "저장소 밖 경로";
        }
        if (!Files.isRegularFile(file)) {
            return "파일 없음";
        }

        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "파일을 읽을 수 없음";
        }
        if (evidence.getEndLine() > lines.size()) {
            return "파일 길이(" + lines.size() + "줄)를 넘는 줄 범위";
        }

        String range = normalize(String.join("\n", lines.subList(evidence.getStartLine() - 1, evidence.getEndLine())));
        return range.contains(normalize(evidence.getQuote())) ? null : "인용한 코드가 해당 줄 범위에 없음";
    }

    // 상대 경로와 체크아웃 안의 절대 경로만 허용 - ../ 등으로 체크아웃 밖 파일을 읽지 않도록 정규화 후 확인
    private static Path resolveInside(Path checkoutDir, String rawPath) {
        try {
            Path root = checkoutDir.toRealPath();
            Path candidate = root.resolve(rawPath.startsWith("./") ? rawPath.substring(2) : rawPath).normalize();
            Path real = Files.exists(candidate) ? candidate.toRealPath() : candidate;
            return real.startsWith(root) ? real : null;
        } catch (IOException e) {
            return null;
        }
    }

    static String normalize(String s) {
        return s.replaceAll("\\s+", " ").trim();
    }

    // 인용 검사에서 실제 코드와 맞지 않은 근거 하나와 사유 - 수정 요청과 제거 대상을 가리킨다
    @Getter
    @AllArgsConstructor
    public static class Mismatch {
        private final int claimIndex;
        private final int evidenceIndex;
        private final AnalysisEvidence evidence;
        private final String reason;
    }
}
