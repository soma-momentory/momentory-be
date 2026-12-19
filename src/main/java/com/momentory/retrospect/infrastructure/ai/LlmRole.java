package com.momentory.retrospect.infrastructure.ai;

/**
 * AI 호출 역할 — 계측 축.
 *
 * <p>파이프라인은 모델명이 아니라 역할만 지정한다. 지금은 모든 역할이 같은 모델을 쓰지만
 * 계측이 역할별로 쌓이므로 나중에 역할→모델 라우팅을 붙일 수 있다.
 */
public enum LlmRole {

    /** 1턴 답변의 이해 확인(요약 + 상황 한 줄 + 안전 판정). 세션당 1회. */
    G1("AI-G1"),
    /** 스크립트 턴 문구·선택지 생성 + 안전 판정. 텍스트/선택지 턴당 1회. */
    G2("AI-G2"),
    /** 처음부터 AI 없이 고정 문구로 나가는 턴(시작 질문 · 체크인 · 악용 응답 등). 호출 0회 — 계측에만 등장. */
    G2_FALLBACK("AI-G2-fallback"),
    /**
     * 대화 턴의 AI 호출이 실패해 고정 문구로 대신 나간 턴. 의도한 고정 턴({@link #G2_FALLBACK})과 같은 이름으로
     * 남기면 장애가 평소의 고정 턴 비율에 묻힌다(2026-11-23). 계측에만 등장.
     */
    G2_FAILED("AI-G2-failed"),
    /** 감정 추출이 실패해 감정 · 사건 없이 일기를 마무리한 완료 턴. 계측에만 등장. */
    G1_FAILED("AI-G1-failed"),
    /** 일기 쓰기가 실패해 대체 일기를 저장한 완료 턴. 계측에만 등장. */
    G4_FAILED("AI-G4-failed"),
    /** 일기 생성(그냥+리프레이밍을 한 호출로). 세션당 1회. */
    G4("AI-G4"),
    /** 바바의 편지 본문(인용 · 관점 · 오늘 밤 질문). 일기 1건당 1회, 실패하면 1회 재시도. */
    LETTER("AI-LETTER"),
    /** 편지 작은 일에 쓸 욕구 고르기 — 바람카드 욕구가 없을 때만. */
    LETTER_NEEDS("AI-LETTER-NEEDS"),
    /** 편지 작은 일 번호 고르기 — 연결표 후보 중에서. */
    LETTER_ACTIONS("AI-LETTER-ACTIONS"),
    /** 편지 생성 전 위험 판정 — 오늘 글과 지난 일기를 나눠 본다. 안전 게이트가 켜졌을 때 일기 1건당 1회. */
    LETTER_JUDGE("AI-LETTER-JUDGE"),
    /** 편지 생성 뒤 검증 — 전달 전에 규칙 위반을 찾는다. 안전 게이트가 켜졌을 때 편지 1통당 1~2회. */
    LETTER_VERIFY("AI-LETTER-VERIFY"),
    /** 소원 심사 — 띄우기 전 판별과 이름 · 연락처 고치기. 소원 1건당 1회. */
    WISH_REVIEW("AI-WISH-REVIEW"),
    /** 그림일기 1단계 — 일기를 4컷 장면으로 나눈다. 그림을 만드는 편지 1통당 1회. */
    LETTER_PICTURE_PLAN("AI-LETTER-PICTURE-PLAN"),
    /** 그림일기 2단계 — 장면 설명과 기준 그림으로 4컷을 그린다. 그림을 만드는 편지 1통당 1회. */
    LETTER_PICTURE_DRAW("AI-LETTER-PICTURE-DRAW"),
    /** 주간 리포트의 글(표지 문장 · 바바가 본 한 주 · 좋은 말 · 공통점 문장). 그 주를 처음 열 때 1회. */
    WEEKLY_REPORT("AI-WEEKLY-REPORT");

    private final String key;

    LlmRole(String key) {
        this.key = key;
    }

    public String key() {
        return key;
    }
}
