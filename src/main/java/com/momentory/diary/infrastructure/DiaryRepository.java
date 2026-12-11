package com.momentory.diary.infrastructure;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import jakarta.persistence.LockModeType;

import com.momentory.diary.domain.Diary;

public interface DiaryRepository extends JpaRepository<Diary, Long> {

    /** 그날의 회고에 딸린 일기 — 회고 한 벌에 하나뿐이다. */
    Optional<Diary> findByRetrospectId(Long retrospectId);

    /** 같은 회고 본문의 중복 수정을 잠금 안에서 비교한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Diary> findByRetrospectIdAndUserId(Long retrospectId, Long userId);

    boolean existsByRetrospectId(Long retrospectId);

    /** 단건 조회 + 소유권 검증 — 남의 일기는 못 연다. */
    Optional<Diary> findByIdAndUserId(Long id, Long userId);

    /** 같은 일기의 동시 수정이 최초 변경 시각을 덮거나 원본을 바꾸지 않도록 직렬화한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select d from Diary d where d.id = :id and d.userId = :userId")
    Optional<Diary> findForEmotionUpdate(@Param("id") Long id, @Param("userId") Long userId);

    /**
     * 이 사용자가 {@code [start, end)} 구간에 남긴 일기가 있는가 — 회고 "하루 한 번" 가드에 쓴다.
     * 오늘 하루(KST)를 서비스가 계산해 넘긴다. 일기는 회고 완료 때만 생기므로, 오늘 일기가 있다는
     * 건 오늘 회고를 이미 완주했다는 뜻이다.
     */
    boolean existsByUserIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(
            Long userId, Instant start, Instant end);

    /**
     * 한 달치 일기 — {@code [start, end)} 반열림 구간(월 경계는 서비스가 KST 로 계산한다).
     * 최신순. {@code idx_diaries_user_created (user_id, created_at)} 를 탄다.
     */
    List<Diary> findByUserIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThanOrderByCreatedAtDesc(
            Long userId, Instant start, Instant end);

    /**
     * 이 사용자의 일기 전체 — 최신순. 보관함 리스트 뷰가 한 번에 훑어본다. 일기는 하루 한 벌만
     * 생기므로(회고 완료 때) 몇 해가 쌓여도 수백 행 규모라 통째로 돌려준다.
     * {@code idx_diaries_user_created (user_id, created_at)} 를 탄다.
     */
    List<Diary> findByUserIdOrderByCreatedAtDesc(Long userId);

    /** 그 시각 전의 가장 최근 일기 — 주간 리포트가 처음 열 주를 고른다. */
    Optional<Diary> findFirstByUserIdAndCreatedAtLessThanOrderByCreatedAtDesc(Long userId, Instant before);
}
