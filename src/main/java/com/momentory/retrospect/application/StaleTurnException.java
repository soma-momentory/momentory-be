package com.momentory.retrospect.application;

/** 이미 다른 턴으로 넘어간 대화에는 이전 질문의 답을 적용할 수 없다. */
public final class StaleTurnException extends RuntimeException {
}
