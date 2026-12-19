package com.momentory.report.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import com.momentory.common.time.DayBoundary;
import com.momentory.report.domain.DayStory;
import com.momentory.report.domain.WeekTone;
import com.momentory.report.domain.WeeklyPages;
import com.momentory.report.domain.WeeklyReportRules;
import com.momentory.report.domain.WeeklyReportWriting;
import com.momentory.report.infrastructure.WeeklyReportWritingRepository;
import com.momentory.report.infrastructure.ai.GeminiWeeklyReportWriter;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * 한 주의 AI 글을 돌려준다 — 있으면 그대로, 없으면 그 자리에서 만들어 저장한다.
 *
 * <p>Gemini 호출은 트랜잭션 밖에서 한다. 실패하면 저장하지 않고 대체 문장을 돌려주므로 다음에 열 때 다시
 * 만든다. 위기 안내가 나온 주는 AI 를 부르지 않는다. 끝나지 않은 주는 글이 바뀔 수 있어 만들지 않는다.
 *
 * <p><b>같은 글을 동시에 두 번 만들지 않는다.</b> 같은 주를 두 화면에서 처음 열면 둘 다 저장된 글이 없다고 보고 각자
 * AI 를 불러, 두 화면이 서로 다른 표지를 받았다. 같은 사용자, 같은 주, 같은 일기 지문의 작성이 진행 중이면 늦게 온
 * 요청은 그 결과를 함께 기다린다. 진행 중 표는 이 프로세스 안에만 있다(운영 서버가 한 대라 충분하다). 서버를 여러 대로
 * 늘리면 DB 행을 먼저 잡는 방식으로 옮겨야 한다.
 */
@Component
class WeeklyWritingService {

    private static final Logger log = LoggerFactory.getLogger(WeeklyWritingService.class);
    static final String PROMPT_VERSION = "v2";

    private final WeeklyReportWritingRepository repository;
    private final GeminiWeeklyReportWriter writer;
    private final TransactionTemplate transaction;
    private final MeterRegistry meters;
    /** 진행 중인 작성 — 끝나면 성공이든 실패든 지운다. 함께 기다린 요청은 같은 결과(실패면 대체 문장)를 받는다. */
    private final ConcurrentHashMap<Key, CompletableFuture<Optional<WeeklyWriting>>> inFlight =
            new ConcurrentHashMap<>();

    /** 지문까지 넣는다 — 기다리는 사이 일기를 고친 요청이 고치기 전 일기로 쓴 글을 받지 않게. */
    private record Key(Long userId, LocalDate weekStart, String digest) {
    }

    WeeklyWritingService(WeeklyReportWritingRepository repository, GeminiWeeklyReportWriter writer,
            TransactionTemplate transaction, MeterRegistry meters) {
        this.repository = repository;
        this.writer = writer;
        this.transaction = transaction;
        this.meters = meters;
    }

    WeeklyWriting ensure(WeeklyMaterials m) {
        long diaryCount = m.stories().size();
        if (WeeklyPages.tone(m.stories()) == WeekTone.CRISIS) {
            return new WeeklyWriting(WeeklyReportRules.QUIET_COVER_LINE, WeeklyReportRules.QUIET_REVIEW, null, null);
        }
        WeeklyWriting fallback = new WeeklyWriting(WeeklyReportRules.fallbackCoverLine(diaryCount), null, null, null);
        if (diaryCount == 0 || !m.weekEnd().isBefore(DayBoundary.today())) {
            return fallback;
        }
        String digest = digest(m);
        Optional<WeeklyWriting> saved = savedWith(m, digest);
        if (saved.isPresent()) {
            return saved.get();
        }
        Key key = new Key(m.userId(), m.weekStart(), digest);
        CompletableFuture<Optional<WeeklyWriting>> mine = new CompletableFuture<>();
        CompletableFuture<Optional<WeeklyWriting>> running = inFlight.putIfAbsent(key, mine);
        if (running != null) {
            return running.join().orElse(fallback);
        }
        try {
            // 앞선 작성이 막 끝나 표에서 빠진 뒤에 들어왔을 수 있다 — 저장된 글을 한 번 더 본다.
            Optional<WeeklyWriting> result = savedWith(m, digest).or(() -> write(m, digest));
            mine.complete(result);
            return result.orElse(fallback);
        } finally {
            inFlight.remove(key, mine);
            // 예외로 끝났으면 기다리던 요청은 대체 문장을 받는다(사실 칸은 그대로 나간다). 다음 요청은 다시 쓴다.
            mine.complete(Optional.empty());
        }
    }

    private Optional<WeeklyWriting> savedWith(WeeklyMaterials m, String digest) {
        return repository.findByUserIdAndWeekStart(m.userId(), m.weekStart())
                .filter(w -> digest.equals(w.getSourceDigest()))
                .map(WeeklyWritingService::toWriting);
    }

    private Optional<WeeklyWriting> write(WeeklyMaterials m, String digest) {
        Optional<WeeklyWriting> written = writer.write(m.userId(), m.weekStart().toString(), m.nickname(), m.stories())
                .flatMap(WeeklyWritingService::checked);
        meters.counter("report.writing", "status", written.isPresent() ? "written" : "failed").increment();
        return written.map(w -> save(m, w, digest));
    }

    /** 표지 문장은 꼭 있어야 한다. 나머지는 어긋나면 그 칸만 비운다 — 화면이 그 칸을 빼고 보여 준다. */
    private static Optional<WeeklyWriting> checked(GeminiWeeklyReportWriter.Draft draft) {
        String cover = WeeklyReportRules.checked(draft.coverLine(), WeeklyReportRules.COVER_LINE_MAX_LENGTH);
        if (cover == null) {
            return Optional.empty();
        }
        return Optional.of(new WeeklyWriting(cover,
                WeeklyReportRules.checked(draft.review(), WeeklyReportRules.REVIEW_MAX_LENGTH),
                WeeklyReportRules.checked(draft.goodWords(), WeeklyReportRules.GOOD_WORDS_MAX_LENGTH),
                WeeklyReportRules.checkedOkLine(draft.okLine())));
    }

    /** 저장한 글을 돌려준다. 다른 쪽이 먼저 저장해 유일 제약에 걸렸으면 그 글을 다시 읽어 돌려준다 — 화면마다 표지가 같게. */
    private WeeklyWriting save(WeeklyMaterials m, WeeklyWriting w, String digest) {
        try {
            transaction.executeWithoutResult(status -> {
                WeeklyReportWriting row = repository.findByUserIdAndWeekStart(m.userId(), m.weekStart())
                        .orElseGet(() -> WeeklyReportWriting.create(m.userId(), m.weekStart()));
                row.write(w.coverLine(), w.review(), w.goodWords(), w.okLine(), digest, PROMPT_VERSION);
                repository.save(row);
            });
            return w;
        } catch (DataIntegrityViolationException e) {
            log.info("weekly writing save skipped reason=concurrent weekStart={}", m.weekStart());
            return repository.findByUserIdAndWeekStart(m.userId(), m.weekStart())
                    .map(WeeklyWritingService::toWriting)
                    .orElse(w);
        }
    }

    private static WeeklyWriting toWriting(WeeklyReportWriting w) {
        return new WeeklyWriting(w.getCoverLine(), w.getReview(), w.getGoodWords(), w.getOkLine());
    }

    /** 글을 쓸 때 본 일기의 지문 — 일기를 고치거나 지우면 달라져서 다시 쓴다. 프롬프트를 바꿔도 마찬가지다. */
    static String digest(WeeklyMaterials m) {
        StringBuilder source = new StringBuilder(PROMPT_VERSION);
        for (DayStory story : m.stories()) {
            source.append('|').append(story.diaryId()).append(':').append(story.diary());
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(source.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
