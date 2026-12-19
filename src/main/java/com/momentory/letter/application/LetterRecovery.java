package com.momentory.letter.application;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.momentory.common.time.DayBoundary;
import com.momentory.letter.infrastructure.LetterPictureRepository;
import com.momentory.letter.infrastructure.LetterRepository;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * 배포로 끊긴 편지와 그림을 다시 실행기에 넣는다(R2b-02). 배포 때 실행기의 큐는 버려지고 진행 중이던 작업은 끊긴다.
 * 편지는 열 때 보충이 메우지만 게이트 ON 이면 AI 없는 기본 편지가 되고, 그림은 열 때 그리지 않아 영영 빠진다.
 *
 * <p><b>준비 완료 바로 뒤가 아니라 {@link #RECOVER_AFTER} 뒤에 한 번 훑는다.</b> 배포 직전에 들어온 작업은 행이 아직
 * 젊다. 준비 완료 직후에 「{@code RECOVER_AFTER} 넘게 멈춘 행」을 찾으면 정작 배포로 끊긴 이 행들을 놓친다. 한 작업의
 * 최악보다 긴 시간을 기다린 뒤 훑으면 배포 전에 끊긴 행은 모두 그보다 오래됐고, 새 프로세스가 지금 만드는 행은 그보다
 * 젊어 건드리지 않는다. 편지는 다음 날 04:00 부터 열리므로 15분 늦게 다시 만들어도 사용자가 기다리지 않는다.
 *
 * <p>같은 행을 두 번 넣어도 안전하다. 편지는 {@code claim} 이 한쪽만 들이고 늦게 끝난 쪽은 저장하지 못하며, 그림도 같은
 * 방식으로 들어간 시도만 쓴다.
 */
@Component
public class LetterRecovery {

    private static final Logger log = LoggerFactory.getLogger(LetterRecovery.class);

    /**
     * 이만큼 손대지 않은 행만 끊긴 것으로 본다. 게이트 ON 의 편지 한 통은 판정, 본문, 욕구, 번호가 각각 30초에 재시도
     * 한 번, 검증과 다시 쓰기까지 이어져 최악 7분 가까이 걸리고, 이어서 그리는 그림이 2분 안쪽이다. 합친 9분에 여유를 둔다.
     */
    static final Duration RECOVER_AFTER = Duration.ofMinutes(15);
    /** 한 번에 다시 넣는 개수 — 실행기 큐(200)를 복구가 다 차지하지 않게 편지와 그림 각각 이만큼만 넣는다. */
    static final int BATCH = 50;
    /**
     * 시도 횟수가 이만큼이면 다시 넣지 않는다. 뒤에서 만들기 한 번, 열 때 보충 한 번이 보통이고, 복구가 한 번 더 넣는다.
     * 프로세스를 죽이는 편지가 배포마다 되살아나는 일을 막는다. 상한을 넘긴 편지도 열 때 보충은 그대로 받는다.
     */
    static final int MAX_ATTEMPTS = 3;

    private final LetterRepository letterRepository;
    private final LetterPictureRepository pictureRepository;
    private final LetterGenerator generator;
    private final LetterPictureGenerator pictures;
    private final LetterTaskLauncher launcher;
    private final MeterRegistry meters;
    /**
     * 이 프로세스가 뜬 시각 — 빈은 시작할 때 한 번 만들어진다. 이보다 늦게 손댄 행은 이 프로세스가 큐에 넣었거나 만드는
     * 중이므로 복구하지 않는다(큐에서 15분 넘게 기다린 편지를 두 번 넣지 않게). 테스트가 바꿀 수 있게 final 이 아니다.
     */
    private Instant startedAt = Instant.now();

    public LetterRecovery(LetterRepository letterRepository, LetterPictureRepository pictureRepository,
            LetterGenerator generator, LetterPictureGenerator pictures, LetterTaskLauncher launcher,
            MeterRegistry meters) {
        this.letterRepository = letterRepository;
        this.pictureRepository = pictureRepository;
        this.generator = generator;
        this.pictures = pictures;
        this.launcher = launcher;
        this.meters = meters;
    }

    @EventListener(ApplicationReadyEvent.class)
    void scheduleOnReady() {
        CompletableFuture.runAsync(() -> {
            try {
                recover();
            } catch (RuntimeException e) {
                log.warn("편지 시작 복구 실패: {}", e.getClass().getSimpleName());
            }
        }, CompletableFuture.delayedExecutor(RECOVER_AFTER.toSeconds(), TimeUnit.SECONDS));
    }

    /** 끊긴 편지와 그림을 실행기에 넣고, 넣은 개수를 돌려준다. */
    public int recover() {
        Instant now = Instant.now();
        Instant fifteenMinutesAgo = now.minus(RECOVER_AFTER);
        Instant before = startedAt.isBefore(fifteenMinutesAgo) ? startedAt : fifteenMinutesAgo;
        LocalDate since = DayBoundary.today().minusDays(1);
        List<LetterRepository.Unfinished> letters = letterRepository.findUnfinished(before, since, MAX_ATTEMPTS, BATCH);
        // 처음 만들던 편지는 회고 커밋 뒤와 같은 작업이다 — 편지를 다 만든 다음 그림 자격을 보고 이어 그린다.
        // 일기를 고쳐 다시 만들던 편지는 그림을 잇지 않는다(수정으로는 새로 그리지 않는다, 2026-11-18 결정).
        letters.forEach(l -> launcher.launch(() -> {
            generator.generateForDiary(l.getDiaryId());
            if (l.getFirstTime()) {
                pictures.generateForDiary(l.getDiaryId());
            }
        }));
        List<Long> drawings = pictureRepository.findStuckDiaryIds(before, since, BATCH);
        drawings.forEach(diaryId -> launcher.launch(() -> pictures.generateForDiary(diaryId)));
        meters.counter("letter.recovery", "kind", "letter").increment(letters.size());
        meters.counter("letter.recovery", "kind", "picture").increment(drawings.size());
        log.info("letter recovery launched letters={} pictures={}", letters.size(), drawings.size());
        return letters.size() + drawings.size();
    }
}
