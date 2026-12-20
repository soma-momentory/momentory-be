package com.momentory.diary.presentation;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 일기 본문 수정 요청 — 회고 완료 화면(C6)의 직접 고치기. 「내가 남긴 오늘」 본문({@code original})만
 * 바꾼다. 바바가 다시 본 오늘·감정은 건드리지 않는다.
 *
 * <p>본문은 AI가 쓴 일기(5~8문장 지시, 출력 길이 제한 없음)를 고친 글이라 직접 쓰기의 500자 상한을
 * 쓸 수 없다. AI 일기가 넘을 일이 없을 만큼 넉넉하게 10,000자로 막는다.
 */
public record DiaryUpdateRequest(
        @Schema(description = "고친 일기 본문", example = "오늘은 생각보다 잘 넘겼다.", maxLength = 10000)
        @NotBlank(message = "일기 본문을 입력해주세요.")
        @Size(max = 10000, message = "일기는 10,000자까지 쓸 수 있어요.")
        String original) {
}
