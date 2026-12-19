package com.momentory.retrospect.domain;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.momentory.retrospect.domain.judgment.TurnJudgmentLog;
import com.momentory.retrospect.domain.safety.SafetyLevel;
import com.momentory.retrospect.domain.strategy.StrategySignals;
import com.momentory.retrospect.domain.strategy.TurnStrategy;

/**
 * 회고 세션 애그리거트 루트 (채팅흐름_v2).
 *
 * <p>세션 스코프 상태를 전부 소유한다 — 진입 컨텍스트(일정·닉네임·관심사), 진행 위치(phase),
 * 일기 작성 슬롯(사건·감정·의미), 감정 탐색 슬롯(감정·바람·바랐던 모습), 대화 로그, 안전
 * 상태. 상태 변경은 이 클래스의 메서드로만 한다.
 *
 * <p>흐름: {@code diary_chat}(≤5턴, 사건·감정·의미 수집) → (사건이 둘이면 {@code await_branch}: 사건 고르기)
 * → {@code emotion_exploration}(감정 → 바람, 2턴) → {@code complete}. 작은 행동은 다음 날 바바의 편지에서
 * 고른다(작은 행동 슬롯은 옛 세션 호환으로만 남는다). 종료·다음 슬롯 선택은 서버(엔진)가 이 슬롯 상태로 결정한다.
 */
public class RetrospectState {

    /**
     * 일기에 담는 사건 수 (모델 비교 계획 §3.1). 대화에서 다루는 이야기 수와는 별개다 — 대화는 이야기 수에 제한이
     * 없고, 끝에 뽑은 사건 가운데 감정이 붙은 것을 먼저 이만큼 고른다({@code GeminiEmotionExtractor}).
     */
    public static final int MAX_EVENTS = 2;

    /** 일기 작성 최대 턴 (채팅흐름_v2). */
    public static final int DIARY_MAX_TURNS = 5;
    /**
     * 일기 작성 권장 최소 턴 — 엔진은 5턴(최대)까지 대화를 이어가지만(조기 종료 금지), AI 에게는
     * 이 값을 하한으로 알려 "최소 이만큼은 소재를 넓혀가라"는 진행 안내에 쓴다({@code PromptFactory}).
     */
    public static final int DIARY_MIN_TURNS = 4;
    /** 감정 탐색 고정 턴 (감정 확인 → 바람 → 작은 행동). */
    public static final int EXPLORATION_MAX_TURNS = 3;

    private final String id;

    // 진입 컨텍스트 (시작 후 불변)
    private String nickname;
    /** 개인화 소재로 고른 일정의 schedules 테이블 id — 없으면(오늘 하루·자유 입력) null. */
    private Long scheduleId;
    /** 개인화 소재로 고른 일정 이름 — 없으면 null('오늘 하루' 회고). */
    private String schedule;
    /** 그 일정에 사용자가 홈에서 단 감정 — 대화 소재로만 쓴다(없으면 null). */
    private Emotion scheduleEmotion;
    private String interest;
    /** 구버전은 직접 질문으로 복원한다. */
    private boolean scheduleHint;
    private int topicTurn;
    private boolean topicEmotionSeen;
    private boolean topicCauseDiscussed;
    private boolean topicEmotionConfirmAsked;
    private boolean topicMeaningSeen;
    private Integer selectedEventId;
    private boolean awaitingEventSelection;
    /** 아침 편지에서 고른 오늘의 작은 일 — 없으면 null(옛 스냅샷 포함). */
    private TodayAction todayAction;
    /** 온보딩 '평소 쉬는 방법' 라벨 — 작은 행동 제안에 선호를 반영한다(없으면 빈 목록). */
    private List<String> restMethods = List.of();

    // 진행 위치
    private Phase phase = Phase.DIARY_CHAT;
    /** 위기 안내로 멈췄을 때 「이어서 얘기하기」가 되돌아갈 phase. hold 중이 아니면 null. */
    private Phase heldFrom;
    /** 현재 턴에서 되물은 횟수 — 게이트 캡용. 전진할 때마다 0으로. */
    private int reasks;
    /** 연속 어뷰징 턴 수 — 캡 도달 시 부드럽게 종료. 정상 답변에 0으로. */
    private int abuseStreak;

    // 일기 작성 슬롯 (diary_chat)
    private int diaryTurn;
    /** 핵심(중심) 사건 — 감정 탐색·바람 카드가 참조하는 유일한 사건. */
    private String event;
    /** 곁가지로 언급된 사건 — 일기 본문에만 가볍게. */
    private final List<String> secondaryEvents = new ArrayList<>();
    /** 사건 — 대화 끝에 {@link com.momentory.retrospect.domain.assistant.EmotionExtractor} 가 감정과 함께 채운다(≤2). */
    private final List<ExtractedEvent> events = new ArrayList<>();
    /** 감정 — 대화 끝에 {@link com.momentory.retrospect.domain.assistant.EmotionExtractor} 가 한 번에 채운다. */
    private final List<ExtractedEmotion> emotions = new ArrayList<>();
    /**
     * 대화에 감정이 없을 때 모델이 고른 <b>화면용</b> 감정 — 추출이 아니라 추론이다.
     * {@link #emotions} 와 섞지 않는다(채점 대상이 아니다). 감정 탐색 1턴의 후보가 빌 때만 쓴다.
     */
    private Emotion inferredEmotion;
    /** 감정 표현이 대화에 한 번이라도 담겼는가 — 이른 종료 판정의 감정 신호. */
    private boolean emotionSeen;
    /** 무엇이 마음에 남았는가. */
    private String meaning;
    /** 생성된 일기 초안 — 채팅 중에는 노출하지 않는다. */
    private String diaryDraft;
    /** 사용자가 「그만할래」로 일기 작성을 끝냈는가. */
    private boolean diaryUserEnded;

    // 감정 탐색 슬롯 (emotion_exploration)
    private boolean explorationEntered;
    private int explorationTurn;
    private final List<Emotion> confirmedEmotions = new ArrayList<>();
    private final List<Need> needs = new ArrayList<>();
    private String desiredState;
    private String smallAction;

    // 기록
    private final List<Message> messages = new ArrayList<>();
    private final SafetyState safety = new SafetyState();
    private int messageSeq;

    /** 직전에 내보낸 선택지 — optionId(1-base 번호 문자열) 해석용. */
    private List<Choice> lastOptions = List.of();

    /**
     * "비슷한 상황의 이전 바람 카드" 조회기 — <b>직렬화하지 않는다</b>. 서비스가 매 턴 세션을 불러온 뒤
     * userId 를 묶어 넣어준다. 엔진은 작은 행동을 제안할 때만 부른다.
     */
    private transient PriorActionCardFinder priorCardFinder = PriorActionCardFinder.NONE;

    /**
     * 이번 요청에서 턴 판단을 할 것인가 — 저장하지 않는다. 대상 계정인지는 애플리케이션 서비스가 정해 켠다.
     */
    private transient boolean turnJudgingEnabled;
    /** 이번 요청에서 판단으로 전략을 골라 응답에 적용할 것인가 — 저장하지 않는다. 켜면 턴 판단도 함께 켜진다. */
    private transient boolean turnStrategyEnabled;
    /** 이번 대화에서 관찰한 전략 신호 — 전략 선택을 한 번도 하지 않았으면 null. */
    private StrategySignals strategySignals;
    /** 이번 요청에서 생긴 판단 기록 — 저장하지 않는다. 애플리케이션 서비스가 꺼내 따로 기록한다. */
    private final transient List<TurnJudgmentLog> judgmentLogs = new ArrayList<>();
    /** 이번 요청에서 회고가 끝났다면 어떻게 끝났는가 — 저장하지 않는다. 애플리케이션 서비스가 세션 행에 옮긴다. */
    private transient RetrospectEndReason endReason;
    /**
     * 이번 요청이 AI 를 기다릴 수 있는 남은 시간 — 저장하지 않는다. 애플리케이션 서비스가 요청을 받은 때 넣는다.
     * 없으면(null) AI 어댑터는 마감 없이 설정된 읽기 한도까지 기다린다.
     */
    private transient TurnBudget turnBudget;

    public RetrospectState(String id) {
        this.id = id;
    }

    // ── 조회 ─────────────────────────────────────────────────────────────

    public String id() {
        return id;
    }

    public String nickname() {
        return nickname;
    }

    public Long scheduleId() {
        return scheduleId;
    }

    public String schedule() {
        return schedule;
    }

    public Emotion scheduleEmotion() {
        return scheduleEmotion;
    }

    public String interest() {
        return interest;
    }

    public List<String> restMethods() {
        return List.copyOf(restMethods);
    }

    public void restMethods(List<String> restMethods) {
        this.restMethods = restMethods == null ? List.of() : List.copyOf(restMethods);
    }

    /** 개인화 소재로 고른 일정이 있는가. false면 '오늘 하루'를 돌아보는 회고다. */
    public boolean hasSchedule() {
        return schedule != null;
    }

    public Phase phase() {
        return phase;
    }

    public SafetyState safety() {
        return safety;
    }

    public List<Message> messages() {
        return List.copyOf(messages);
    }

    public PriorActionCardFinder priorCardFinder() {
        return priorCardFinder;
    }

    // ── 시작 ─────────────────────────────────────────────────────────────

    /**
     * 회고를 연다 — 개인화 소재({@code schedule}, 없으면 null)와 프로필을 심고 일기 작성 채팅에서
     * 시작한다. v2 는 시작 시 감정을 고르지 않는다.
     */
    public void begin(String schedule, Emotion scheduleEmotion, Long scheduleId, String nickname,
            String interest) {
        this.schedule = schedule;
        this.scheduleEmotion = scheduleEmotion;
        this.scheduleId = scheduleId;
        this.nickname = nickname;
        this.interest = interest;
        this.phase = Phase.DIARY_CHAT;
    }

    // ── 진행 ─────────────────────────────────────────────────────────────

    /** 진행 중인 단계로 옮긴다 — 끝내는 것은 종료 사유를 함께 남기는 {@link #complete} · {@link #stop} 으로만 한다. */
    public void changePhase(Phase phase) {
        if (phase.isTerminal()) {
            throw new IllegalArgumentException("terminal phase needs an end reason: " + phase);
        }
        this.phase = phase;
    }

    /** 일기까지 마치고 회고를 끝낸다 — 어떻게 끝났는지 함께 남긴다. */
    public void complete(RetrospectEndReason reason) {
        this.endReason = Objects.requireNonNull(reason, "reason must not be null");
        this.phase = Phase.COMPLETE;
    }

    /** 일기 없이 회고를 멈춘다(악용 반복) — 어떻게 끝났는지 함께 남긴다. */
    public void stop(RetrospectEndReason reason) {
        this.endReason = Objects.requireNonNull(reason, "reason must not be null");
        this.phase = Phase.ENDED;
    }

    /** 이번 요청에서 회고가 끝났다면 그 사유. 끝나지 않았으면 null. */
    public RetrospectEndReason endReason() {
        return endReason;
    }

    /** 위기 안내로 멈춘다 — 지금 phase 를 기억해 두고 {@link Phase#SAFETY_HOLD} 로 넘어간다. */
    public void holdForSafety() {
        this.heldFrom = this.phase;
        this.phase = Phase.SAFETY_HOLD;
    }

    /** 「이어서 얘기하기」 — 멈추기 전 phase 로 되돌리고 정지 신호를 거둔다. 되돌아간 phase 를 준다. */
    public Phase resumeFromHold() {
        Phase target = heldFrom != null ? heldFrom : Phase.DIARY_CHAT;
        this.phase = target;
        this.heldFrom = null;
        this.safety.reset();
        return target;
    }

    // ── 게이트(재질문 캡) ────────────────────────────────────────────────

    public int reasks() {
        return reasks;
    }

    public void bumpReask() {
        reasks++;
    }

    public void resetReask() {
        reasks = 0;
    }

    public int abuseStreak() {
        return abuseStreak;
    }

    public void bumpAbuse() {
        abuseStreak++;
    }

    public void resetAbuse() {
        abuseStreak = 0;
    }

    // ── 일기 작성 슬롯 ───────────────────────────────────────────────────

    public int diaryTurn() {
        return diaryTurn;
    }

    public void bumpDiaryTurn() {
        diaryTurn++;
        topicTurn++;
    }

    public String event() {
        return event;
    }

    public void event(String event) {
        if (event != null && !event.isBlank()) {
            String next = event.strip();
            if (!next.equals(this.event)) {
                if (this.event != null && !secondaryEvents.contains(this.event)) {
                    secondaryEvents.add(this.event);
                }
                secondaryEvents.remove(next);
                this.topicTurn = 0;
                this.topicEmotionSeen = false;
                this.topicCauseDiscussed = false;
                this.topicEmotionConfirmAsked = false;
                this.topicMeaningSeen = false;
            }
            this.event = next;
        }
    }

    public boolean scheduleHint() {
        return scheduleHint;
    }

    public void scheduleHint(boolean hint) {
        this.scheduleHint = hint;
    }

    public int topicTurn() {
        return topicTurn;
    }

    public boolean topicEmotionSeen() {
        return topicEmotionSeen;
    }

    public boolean topicCauseDiscussed() {
        return topicCauseDiscussed;
    }

    public void markTopicCauseDiscussed() {
        topicCauseDiscussed = true;
    }

    /** 감정과 이유를 들은 뒤 바바가 이해한 감정이 맞는지 이 소재에서 이미 확인했는가. */
    public boolean topicEmotionConfirmAsked() {
        return topicEmotionConfirmAsked;
    }

    public void markTopicEmotionConfirmAsked() {
        topicEmotionConfirmAsked = true;
    }

    public boolean topicMeaningSeen() {
        return topicMeaningSeen;
    }

    public boolean shouldSwitchTopic() {
        // 소재의 첫 발화에는 공감만 하고 한 번 더 답할 여지를 둔다. 이후 의미·생각은 더 캐묻지 않는다.
        return topicTurn >= 2;
    }

    public TodayAction todayAction() {
        return todayAction;
    }

    /** 오늘의 작은 일을 첫 질문으로 물었다 — 답을 받은 뒤 {@code followUp} 을 이어서 묻는다. */
    public void askTodayAction(TodayAction action, String followUp) {
        this.todayAction = action.asked(followUp);
    }

    public boolean awaitingTodayAction() {
        return todayAction != null && todayAction.awaiting();
    }

    public void answerTodayAction() {
        if (todayAction != null) {
            this.todayAction = todayAction.answered();
        }
    }

    /** 「해 봤어요」 뒤에 해 보니 어땠는지를 물었다. */
    public void askTodayActionReflection() {
        if (todayAction != null) {
            this.todayAction = todayAction.askedReflection();
        }
    }

    public boolean awaitingTodayActionReflection() {
        return todayAction != null && todayAction.awaitingReflection();
    }

    public boolean awaitingEventSelection() {
        return awaitingEventSelection;
    }

    public void awaitEventSelection() {
        this.awaitingEventSelection = true;
    }

    public Integer selectedEventId() {
        return selectedEventId;
    }

    public Optional<ExtractedEvent> selectedEvent() {
        return events.stream().filter(e -> Integer.valueOf(e.id()).equals(selectedEventId)).findFirst();
    }

    public boolean selectEvent(int id) {
        if (events.stream().noneMatch(e -> e.id() == id)) {
            return false;
        }
        this.selectedEventId = id;
        this.awaitingEventSelection = false;
        return true;
    }

    public List<ExtractedEmotion> selectedEventEmotions() {
        return emotions.stream().filter(e -> selectedEventId != null
                && selectedEventId.equals(e.eventId())).toList();
    }

    public List<String> secondaryEvents() {
        return List.copyOf(secondaryEvents);
    }

    public void addSecondaryEvents(Collection<String> events) {
        if (events == null) {
            return;
        }
        for (String e : events) {
            if (e != null && !e.isBlank() && !secondaryEvents.contains(e.strip())) {
                secondaryEvents.add(e.strip());
            }
        }
    }

    /**
     * 대화 <b>중</b>에 서버가 아는 사건 수 — 핵심 사건 + 곁가지.
     *
     * <p>확정 사건({@link #events()})은 대화가 끝난 뒤 추출 콜이 채우므로 대화 중에는 비어 있다.
     * 그래서 슬롯으로 근사한다. "새 소재를 열 질문을 할지" 판단하는 데만 쓰므로 정확한 수가
     * 아니어도 된다 — 과소평가하면 질문 하나가 더 열릴 뿐이다.
     */
    public int knownEventCount() {
        return (event != null ? 1 : 0) + secondaryEvents.size();
    }

    public List<ExtractedEvent> events() {
        return List.copyOf(events);
    }

    /** 대화 끝에 추출한 사건으로 채운다 — 요약이 있는 것만, 최대 {@link #MAX_EVENTS}개. */
    public void events(List<ExtractedEvent> extracted) {
        events.clear();
        if (extracted == null) {
            return;
        }
        for (ExtractedEvent e : extracted) {
            if (e != null && e.summary() != null && events.size() < MAX_EVENTS) {
                events.add(e);
            }
        }
    }

    /**
     * 감정 탐색·바람 카드가 가리키는 <b>대표 사건</b> — 근거 발화가 가장 많은 것(=가장 많이 이야기한
     * 일). 동점이면 먼저 나온 사건이다.
     *
     * <p>{@link #event()} 슬롯을 쓰지 않는 이유: 그 값은 매 턴 덮어써서 <b>사건을 언급한 마지막 턴</b>
     * 의 것이 된다(최신성 편향). 사용자에게 "그 일"이 무엇인지 물을 때 직전 대화가 답이 되면 안 된다.
     * 여기서는 추출이 대화 전체를 보고 만든 {@link #events()} 를 쓴다.
     */
    public Optional<ExtractedEvent> mainEvent() {
        return events.stream().max(Comparator.comparingInt(e -> e.evidence().size()));
    }

    /**
     * 바람 카드의 상황이자 감정 탐색 프롬프트(바람·작은 행동)에 넣는 사건 — 대표 사건 요약.
     *
     * <p>카드와 프롬프트가 같은 값을 써야 한다. 프롬프트가 {@link #event()} 슬롯을 쓰던 때는 카드
     * 상황은 점심 약속인데 행동은 다른 일을 겨냥하거나, 사건 대신 "~하겠다는 다짐" 같은 마음 상태가
     * 재료로 들어가 행동이 물 한 잔·심호흡 같은 일반론으로 흘렀다(2026-10 바람카드 점검).
     */
    public String cardSituation() {
        return selectedEvent().or(this::mainEvent).map(e -> e.summary() != null ? e.summary() : e.topicLabel())
                .orElseGet(() -> event != null ? event
                        : hasSchedule() ? schedule() + "에서 있었던 일"
                        : "오늘 하루 있었던 일");
    }

    public List<ExtractedEmotion> emotions() {
        return List.copyOf(emotions);
    }

    /**
     * 대화 끝에 추출한 감정으로 채운다 — <b>정규화된 것만</b> 남긴다. 12종 밖이라 {@code normalized}
     * 가 비는 항목은 어디서도 쓰지 못하면서 {@link #inferredEmotion(Emotion)} 게이트만 막으므로
     * 여기서 걸러낸다.
     */
    public void emotions(List<ExtractedEmotion> extracted) {
        emotions.clear();
        if (extracted != null) {
            for (ExtractedEmotion e : extracted) {
                if (e != null && e.normalized() != null) {
                    emotions.add(e);
                }
            }
        }
    }

    public Emotion inferredEmotion() {
        return inferredEmotion;
    }

    /** 뽑은 감정이 있으면 추론값은 두지 않는다. */
    public void inferredEmotion(Emotion inferred) {
        this.inferredEmotion = emotions.isEmpty() ? inferred : null;
    }

    public boolean emotionSeen() {
        return emotionSeen;
    }

    public void markEmotionSeen() {
        this.emotionSeen = true;
        this.topicEmotionSeen = true;
    }

    public String meaning() {
        return meaning;
    }

    public void meaning(String meaning) {
        if (meaning != null && !meaning.isBlank()) {
            this.meaning = meaning.strip();
            this.topicMeaningSeen = true;
        }
    }

    public String diaryDraft() {
        return diaryDraft;
    }

    public void diaryDraft(String diaryDraft) {
        this.diaryDraft = diaryDraft == null ? null : diaryDraft.strip();
    }

    public boolean diaryUserEnded() {
        return diaryUserEnded;
    }

    public void markDiaryUserEnded() {
        this.diaryUserEnded = true;
    }

    /** 세 정보(사건·감정·의미)가 다 모였는가 — 이른 종료 판정. */
    public boolean diarySlotsComplete() {
        return event != null && emotionSeen && meaning != null;
    }

    /** 일기 작성 턴을 다 썼는가. */
    public boolean diaryTurnsExhausted() {
        return diaryTurn >= DIARY_MAX_TURNS;
    }

    // ── 감정 탐색 슬롯 ───────────────────────────────────────────────────

    public boolean explorationEntered() {
        return explorationEntered;
    }

    public void enterExploration() {
        this.explorationEntered = true;
        this.explorationTurn = 0;
        this.phase = Phase.EMOTION_EXPLORATION;
    }

    public int explorationTurn() {
        return explorationTurn;
    }

    public void bumpExplorationTurn() {
        explorationTurn++;
    }

    public List<Emotion> confirmedEmotions() {
        return List.copyOf(confirmedEmotions);
    }

    public void confirmEmotions(Collection<Emotion> chosen) {
        confirmedEmotions.clear();
        if (chosen != null) {
            for (Emotion e : chosen) {
                if (e != null && !confirmedEmotions.contains(e)) {
                    confirmedEmotions.add(e);
                }
            }
        }
    }

    public List<Need> needs() {
        return List.copyOf(needs);
    }

    public void chooseNeeds(Collection<Need> chosen) {
        needs.clear();
        if (chosen != null) {
            for (Need n : chosen) {
                if (n != null && !needs.contains(n)) {
                    needs.add(n);
                }
            }
        }
    }

    public String desiredState() {
        return desiredState;
    }

    public void desiredState(String desiredState) {
        if (desiredState != null && !desiredState.isBlank()) {
            this.desiredState = desiredState.strip();
        }
    }

    public String smallAction() {
        return smallAction;
    }

    public void smallAction(String smallAction) {
        if (smallAction != null && !smallAction.isBlank()) {
            this.smallAction = smallAction.strip();
        }
    }

    // ── 선택지 ───────────────────────────────────────────────────────────

    public void lastOptions(List<Choice> options) {
        this.lastOptions = options == null ? List.of() : List.copyOf(options);
    }

    public List<Choice> lastOptions() {
        return List.copyOf(lastOptions);
    }

    /** 1-base 번호 문자열(optionId)로 직전 선택지를 해석한다. */
    public Optional<Choice> resolveChoice(String optionId) {
        if (optionId == null) {
            return Optional.empty();
        }
        try {
            int idx = Integer.parseInt(optionId.strip()) - 1;
            return idx >= 0 && idx < lastOptions.size()
                    ? Optional.of(lastOptions.get(idx))
                    : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    public void priorCardFinder(PriorActionCardFinder finder) {
        this.priorCardFinder = finder == null ? PriorActionCardFinder.NONE : finder;
    }

    public void turnBudget(TurnBudget budget) {
        this.turnBudget = budget;
    }

    /** 이번 요청의 시간 예산. 넣지 않았으면 null. */
    public TurnBudget turnBudget() {
        return turnBudget;
    }

    public void enableTurnJudging() {
        this.turnJudgingEnabled = true;
    }

    public boolean turnJudgingEnabled() {
        return turnJudgingEnabled;
    }

    public void enableTurnStrategy() {
        this.turnJudgingEnabled = true;
        this.turnStrategyEnabled = true;
    }

    public boolean turnStrategyEnabled() {
        return turnStrategyEnabled;
    }

    public StrategySignals strategySignals() {
        return strategySignals == null ? StrategySignals.initial() : strategySignals;
    }

    public void strategySignals(StrategySignals signals) {
        this.strategySignals = signals;
    }

    public void logJudgment(TurnJudgmentLog log) {
        judgmentLogs.add(log);
    }

    /** 방금 남긴 판단 기록에 고른 전략과 적용 여부를 덧붙인다. */
    public void logStrategy(TurnStrategy strategy, String policyVersion, boolean applied) {
        if (!judgmentLogs.isEmpty()) {
            judgmentLogs.set(judgmentLogs.size() - 1,
                    judgmentLogs.getLast().withStrategy(strategy, policyVersion, applied));
        }
    }

    /** 방금 남긴 판단 기록에 이 턴에 바바가 그때의 기분을 물었는지를 덧붙인다. */
    public void logAskedFeeling(boolean asked) {
        if (!judgmentLogs.isEmpty()) {
            judgmentLogs.set(judgmentLogs.size() - 1, judgmentLogs.getLast().withAskedFeeling(asked));
        }
    }

    /** 방금 남긴 판단 기록에 이 턴에 열린 탐색 질문이 실제로 나갔는지를 덧붙인다. */
    public void logQuestionSent(boolean sent) {
        if (!judgmentLogs.isEmpty()) {
            judgmentLogs.set(judgmentLogs.size() - 1, judgmentLogs.getLast().withQuestionSent(sent));
        }
    }

    /** 방금 남긴 판단 기록에 이 답변이 새 이야기의 시작이었는지를 덧붙인다. */
    public void logNewTopic(boolean started) {
        if (!judgmentLogs.isEmpty()) {
            judgmentLogs.set(judgmentLogs.size() - 1, judgmentLogs.getLast().withNewTopic(started));
        }
    }

    /** 방금 남긴 판단 기록에 이 턴의 문장 생성이 실패했음을 표시한다. */
    public void logGenerationFailed() {
        if (!judgmentLogs.isEmpty()) {
            judgmentLogs.set(judgmentLogs.size() - 1, judgmentLogs.getLast().withGenerationFailed());
        }
    }

    /** 이번 요청에서 생긴 판단 기록을 꺼내고 비운다. */
    public List<TurnJudgmentLog> drainJudgmentLogs() {
        List<TurnJudgmentLog> drained = List.copyOf(judgmentLogs);
        judgmentLogs.clear();
        return drained;
    }

    // ── 메시지 ───────────────────────────────────────────────────────────

    public Message addAssistantMessage(String content) {
        Message m = new Message("m" + (++messageSeq), Message.ROLE_ASSISTANT, content, null);
        messages.add(m);
        return m;
    }

    public Message addUserMessage(String content) {
        Message m = new Message("m" + (++messageSeq), Message.ROLE_USER, content, null);
        messages.add(m);
        return m;
    }

    // ── 안전 ─────────────────────────────────────────────────────────────

    /** @return 레벨이 올라갔으면 true (호출자가 도메인 이벤트를 낸다) */
    public boolean mergeSafety(SafetyLevel level, Collection<String> flags, String msgId) {
        return safety.merge(level, flags, msgId);
    }

    // ── 영속화 스냅샷 ────────────────────────────────────────────────────

    public RetrospectStateSnapshot toSnapshot() {
        return new RetrospectStateSnapshot(
                id, nickname, scheduleId, schedule, scheduleEmotion, interest,
                List.copyOf(restMethods), phase, heldFrom, reasks, abuseStreak,
                diaryTurn, event, List.copyOf(secondaryEvents), List.copyOf(events),
                List.copyOf(emotions), inferredEmotion, emotionSeen,
                meaning, diaryDraft, diaryUserEnded,
                explorationEntered, explorationTurn, List.copyOf(confirmedEmotions),
                List.copyOf(needs), desiredState, smallAction,
                new ArrayList<>(messages),
                new RetrospectStateSnapshot.SafetySnapshot(
                        safety.level(), safety.flags(), safety.lastFlaggedMsgId()),
                List.copyOf(lastOptions), messageSeq, scheduleHint, topicTurn, topicEmotionSeen,
                topicMeaningSeen, selectedEventId, awaitingEventSelection, todayAction, topicCauseDiscussed,
                topicEmotionConfirmAsked, strategySignals);
    }

    public static RetrospectState fromSnapshot(RetrospectStateSnapshot s) {
        RetrospectState state = new RetrospectState(s.id());
        state.nickname = s.nickname();
        state.scheduleId = s.scheduleId();
        state.schedule = s.schedule();
        state.scheduleEmotion = s.scheduleEmotion();
        state.interest = s.interest();
        state.restMethods = s.restMethods() == null ? List.of() : List.copyOf(s.restMethods());
        state.phase = s.phase();
        state.heldFrom = s.heldFrom();
        state.reasks = s.reasks();
        state.abuseStreak = s.abuseStreak();
        state.diaryTurn = s.diaryTurn();
        state.event = s.event();
        if (s.secondaryEvents() != null) {
            state.secondaryEvents.addAll(s.secondaryEvents());
        }
        if (s.events() != null) {
            state.events.addAll(s.events());
        }
        if (s.emotions() != null) {
            state.emotions.addAll(s.emotions());
        }
        state.inferredEmotion = s.inferredEmotion();
        state.emotionSeen = s.emotionSeen();
        state.meaning = s.meaning();
        state.diaryDraft = s.diaryDraft();
        state.diaryUserEnded = s.diaryUserEnded();
        state.explorationEntered = s.explorationEntered();
        state.explorationTurn = s.explorationTurn();
        if (s.confirmedEmotions() != null) {
            state.confirmedEmotions.addAll(s.confirmedEmotions());
        }
        if (s.needs() != null) {
            state.needs.addAll(s.needs());
        }
        state.desiredState = s.desiredState();
        state.smallAction = s.smallAction();
        if (s.messages() != null) {
            state.messages.addAll(s.messages());
        }
        if (s.safety() != null) {
            state.safety.merge(s.safety().level(), s.safety().flags(),
                    s.safety().lastFlaggedMsgId());
        }
        state.lastOptions = s.lastOptions() == null ? List.of() : List.copyOf(s.lastOptions());
        state.messageSeq = s.messageSeq();
        state.scheduleHint = Boolean.TRUE.equals(s.scheduleHint());
        state.topicTurn = s.topicTurn() == null ? 0 : s.topicTurn();
        state.topicEmotionSeen = Boolean.TRUE.equals(s.topicEmotionSeen());
        state.topicCauseDiscussed = Boolean.TRUE.equals(s.topicCauseDiscussed());
        state.topicEmotionConfirmAsked = Boolean.TRUE.equals(s.topicEmotionConfirmAsked());
        state.strategySignals = s.strategySignals();
        state.topicMeaningSeen = Boolean.TRUE.equals(s.topicMeaningSeen());
        state.selectedEventId = s.selectedEventId();
        state.awaitingEventSelection = Boolean.TRUE.equals(s.awaitingEventSelection());
        state.todayAction = s.todayAction();
        // 이미 감정 탐색 중이던 구버전 세션은 기존 대표 사건을 유지한다.
        if (state.explorationEntered && state.selectedEventId == null) {
            state.mainEvent().ifPresent(e -> state.selectedEventId = e.id());
        }
        return state;
    }
}
