package com.momentory.report.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.momentory.report.domain.DayStory;
import com.momentory.report.domain.WeeklyReportWriting;
import com.momentory.report.infrastructure.WeeklyReportWritingRepository;
import com.momentory.report.infrastructure.ai.GeminiWeeklyReportWriter;
import com.momentory.retrospect.domain.Emotion;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class WeeklyWritingServiceTest {

    private static final LocalDate SUNDAY = LocalDate.of(2026, 8, 16);

    private final WeeklyReportWritingRepository repository = mock(WeeklyReportWritingRepository.class);
    private final GeminiWeeklyReportWriter writer = mock(GeminiWeeklyReportWriter.class);
    private final WeeklyWritingService service = new WeeklyWritingService(repository, writer,
            new TransactionTemplate(mock(PlatformTransactionManager.class)), new SimpleMeterRegistry());

    private final WeeklyMaterials m = new WeeklyMaterials(1L, SUNDAY, SUNDAY.plusDays(6), "바바",
            List.of(new DayStory(10L, SUNDAY, Emotion.CALM, null, null, null, false, false, null, "본문", List.of())),
            List.of(), List.of(), List.of());

    @Test
    void saveConflictReturnsTheRowSavedFirst() {
        // 다른 프로세스나 진행 중 표 밖의 요청이 먼저 저장해 유일 제약에 걸린 경우 — 그 글을 다시 읽어 돌려준다.
        WeeklyReportWriting first = savedRow(WeeklyWritingService.digest(m));
        conflictThenReread(first);

        assertThat(service.ensure(m).coverLine()).isEqualTo("먼저 저장된 표지");
    }

    @Test
    void saveConflictWithRowWrittenFromOtherDiariesReturnsOwnWriting() {
        // 먼저 저장한 쪽은 고치기 전 일기로 썼다(지문이 다르다) — 그 글이 아니라 이 요청의 일기로 쓴 글을 돌려준다.
        conflictThenReread(savedRow("other-digest"));

        assertThat(service.ensure(m).coverLine()).isEqualTo("내가 쓴 표지");
    }

    private WeeklyReportWriting savedRow(String digest) {
        WeeklyReportWriting first = WeeklyReportWriting.create(1L, SUNDAY);
        first.write("먼저 저장된 표지", null, null, null, digest, WeeklyWritingService.PROMPT_VERSION);
        return first;
    }

    private void conflictThenReread(WeeklyReportWriting first) {
        when(repository.findByUserIdAndWeekStart(1L, SUNDAY))
                .thenReturn(Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(first));
        when(writer.write(any(), any(), any(), any()))
                .thenReturn(Optional.of(new GeminiWeeklyReportWriter.Draft("내가 쓴 표지", null, null, null)));
        when(repository.save(any())).thenThrow(new DataIntegrityViolationException("uk"));
    }
}
