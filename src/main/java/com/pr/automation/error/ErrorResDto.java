package com.pr.automation.error;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;

// API 오류 응답 본문 - 에러 코드, 메시지, 상세 내용을 일관된 형식으로 전달
@Getter
@Builder
@AllArgsConstructor
public class ErrorResDto {

    private final String code;
    private final String msg;
    private final String detail;

    public static ErrorResDto from(AutomationException e) {
        return new ErrorResDto(e.getErrorCode().name(), e.getErrorCode().getMessage(), e.getDetail());
    }

    public static ErrorResDto of(String code, String msg) {
        return new ErrorResDto(code, msg, null);
    }
}
