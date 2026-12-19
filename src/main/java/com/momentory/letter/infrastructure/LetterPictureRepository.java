package com.momentory.letter.infrastructure;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import com.momentory.letter.domain.LetterPicture;

public interface LetterPictureRepository extends JpaRepository<LetterPicture, Long> {

    /**
     * 그리기에 들어간다 — 같은 편지에 두 번 와도 한쪽만 1을 받는다. 행이 이미 있으면(다 그림 · 실패 · 그리는 중)
     * 다시 그리지 않는다. 일기를 고쳐 편지를 다시 만들어도 그림은 그대로 둔다(2026-11-18 결정 · 비용).
     *
     * <p>예외는 하나다. 배포로 끊겨 GENERATING 으로 멈춘 행(started_at 이 {@code stuckBefore} 보다 이르다)에는
     * 한 번 더 들어간다. 처음 들어간 행만 started_at 과 created_at 이 같으므로, 다시 들어간 행이 또 멈추면
     * 더는 들어가지 않는다(시도 두 번까지).
     */
    @Transactional
    @Modifying
    @Query(value = """
            insert into letter_pictures (letter_id, status, prompt_version, started_at, created_at, updated_at)
            values (:letterId, 'GENERATING', :promptVersion, :now, :now, :now)
            on conflict (letter_id) do update
               set started_at = excluded.started_at, updated_at = excluded.updated_at
             where letter_pictures.status = 'GENERATING'
               and letter_pictures.started_at < :stuckBefore
               and letter_pictures.started_at = letter_pictures.created_at
            """, nativeQuery = true)
    int claim(@Param("letterId") Long letterId, @Param("promptVersion") String promptVersion,
            @Param("now") Instant now, @Param("stuckBefore") Instant stuckBefore);

    /** 시작 복구 대상 — 끊겨 멈춘 첫 시도의 그림을, 최근 편지만 오래된 것부터 고른다. */
    @Query(value = """
            select l.diary_id from letter_pictures p join letters l on l.id = p.letter_id
             where p.status = 'GENERATING'
               and p.started_at < :stuckBefore
               and p.started_at = p.created_at
               and l.letter_date >= :since
             order by p.started_at
             limit :limit
            """, nativeQuery = true)
    List<Long> findStuckDiaryIds(@Param("stuckBefore") Instant stuckBefore, @Param("since") LocalDate since,
            @Param("limit") int limit);

    /**
     * 지금 편지와 함께 보여 줄 그림이 있는가. 다 그렸고, 편지를 다 만든 뒤에 그리기 시작한 그림만이다.
     *
     * <p>그림은 편지 글을 다 만든 다음에 그리기 시작한다. 일기를 고쳐 편지를 다시 만들면 다 만든 시각만 새로 찍히고
     * 그림은 다시 그리지 않으므로(2026-11-18 결정), 그 시각보다 먼저 시작한 그림은 고치기 전 일기를 그린 것이다. 행과
     * 그림은 지우지 않고 응답에서만 뺀다. 끊긴 그림을 복구가 다시 그렸다면 시작 시각이 새로 찍히고 그때의 일기를 그린다.
     */
    @Query("""
            select count(p) > 0 from LetterPicture p join Letter l on l.id = p.letterId
             where p.letterId = :letterId
               and p.status = com.momentory.letter.domain.LetterPictureStatus.READY
               and (l.generatedAt is null or p.startedAt >= l.generatedAt)
            """)
    boolean existsDrawnForCurrentLetter(@Param("letterId") Long letterId);
}
