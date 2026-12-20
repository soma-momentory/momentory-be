-- 마이그레이션 하나가 잠금을 기다리는 시간의 상한. Flyway가 버전 파일마다 그 트랜잭션 안에서 먼저 실행한다.
-- 이 파일은 db/migration이 아니라 db/callback에 둔다(application.yml의 spring.flyway.locations 주석 참고).
--
-- 2026-11-18 배포에서 V48의 ALTER가 열려 있던 읽기 트랜잭션 하나를 24분 기다렸다. 상한이 없으면 배포가
-- 언제 끝날지 알 수 없고, 배포기가 포기한 뒤에 마이그레이션이 뒤늦게 적용될 수도 있다.
--
-- 세 번째 인자 true는 SET LOCAL과 같아서 이 트랜잭션이 끝나면 사라진다. 세션 설정(SET,
-- spring.flyway.init-sqls)으로 걸면 Flyway가 앱의 커넥션 풀에서 빌린 연결에 남아 일반 요청까지 제한을 물려받는다.
-- 트랜잭션 밖에서 도는 마이그레이션(CREATE INDEX CONCURRENTLY처럼 따로 설정한 파일)에는 걸리지 않는다.
--
-- 기본 25초의 근거: 홈서버 배포기는 운영 입구를 닫고 새 컨테이너를 띄운 뒤, 도커 건강 검사(시작 유예 60초,
-- 5초 간격, 3회)가 unhealthy로 바뀌는 70~76초쯤에 포기하고 자동으로 되돌리지 않는다. 앱이 건강해지는 데
-- 35~39초가 걸리므로 잠금을 기다릴 수 있는 시간은 약 30초다. 상한이 그보다 길면 "배포기는 포기했는데
-- 마이그레이션은 뒤늦게 적용된" 상태가 생긴다. 그보다 짧게 두어, 기다린 끝에 성공하거나 스키마를 건드리지
-- 않고 실패하거나 둘 중 하나로 끝나게 한다. 배포기의 유예 시간이나 앱의 기동 시간이 바뀌면 함께 바꾼다.
--
-- 바꿀 때는 배포 없이 DB에서 바꾼다. 슈퍼유저로 실행하고 단위를 꼭 붙인다(단위가 없으면 밀리초다).
--   ALTER DATABASE <이름> SET momentory.migration_lock_timeout = '40s';
SELECT set_config(
    'lock_timeout',
    coalesce(nullif(current_setting('momentory.migration_lock_timeout', true), ''), '25s'),
    true
);
