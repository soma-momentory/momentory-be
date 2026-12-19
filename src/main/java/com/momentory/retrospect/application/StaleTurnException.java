package com.momentory.retrospect.application;

/**
 * 이 요청을 지금 대화에 적용할 수 없다 — 이미 다른 턴으로 넘어갔거나, 같은 회고의 앞 요청이 끝나기를 기다리다
 * 상한을 넘겼다. 어느 쪽이든 아무것도 처리하지 않았고, 앱은 400 {@code INVALID_REQUEST} 를 받아 다시 보내라고 안내한다.
 */
public final class StaleTurnException extends RuntimeException {
}
