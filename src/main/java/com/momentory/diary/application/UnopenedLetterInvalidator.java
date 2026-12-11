package com.momentory.diary.application;

/** 실제 본문 변경과 같은 트랜잭션에서 미열람 편지를 재생성 대상으로 표시한다. */
public interface UnopenedLetterInvalidator {
    int markStale(Long diaryId);
}
