package com.momentory.memo.presentation;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record DailyMemoRequest(
        @Schema(description = "하루 메모 내용", example = "오늘 회의가 많았지만 잘 마무리했다.", maxLength = 2000)
        @NotBlank(message = "메모 내용을 입력해주세요.")
        @Size(max = 2000, message = "메모는 2,000자까지 쓸 수 있어요.")
        String content
) {

    public DailyMemoRequest {
        content = content == null ? null : content.strip();
    }
}
