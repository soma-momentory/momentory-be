package com.momentory.config;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * 마이그레이션이 잠금을 끝없이 기다리지 않는지 본다. 11월 18일 배포는 V48의 ALTER가 열려 있던 읽기
 * 트랜잭션 하나를 24분 기다렸다. 제한은 마이그레이션 트랜잭션 안에서만 살아야 한다. Flyway는 앱의
 * 커넥션 풀에서 연결을 빌리므로, 세션 설정으로 걸면 그 연결을 다시 쓰는 일반 요청까지 제한을 물려받는다.
 */
@Testcontainers(disabledWithoutDocker = true)
class MigrationLockTimeoutIntegrationTest {

    private static final int POOL_SIZE = 3;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg17"));

    static HikariDataSource pool;

    @AfterAll
    static void closePool() {
        pool.close();
    }

    @Test
    void migrationGivesUpOnALockWithinTheLimitAndLeavesThePoolUntouched() throws SQLException {
        // 1. 기본 제한(25초)은 마이그레이션 트랜잭션 안에서 보이고, 풀로 돌아간 연결에는 남지 않는다.
        pool = openPool();
        flyway("classpath:db/locktest/probe").migrate();

        assertThat(queryString("SELECT seen FROM lock_timeout_probe")).isEqualTo("25s");
        assertThat(lockTimeoutOfEveryPooledConnection()).containsOnly("0");

        // 25초를 실제로 기다리지 않으려고 운영에서 값을 바꾸는 그 방법으로 줄인다. 새 연결부터 적용된다.
        pool.close();
        try (Connection admin = POSTGRES.createConnection("");
             Statement statement = admin.createStatement()) {
            statement.execute("ALTER DATABASE \"" + POSTGRES.getDatabaseName()
                    + "\" SET momentory.migration_lock_timeout = '2s'");
        }
        pool = openPool();

        // 2. 읽기 트랜잭션이 표를 쥐고 있으면 ALTER는 제한 시간 뒤에 포기하고, 흔적을 남기지 않는다.
        try (Connection reader = POSTGRES.createConnection("")) {
            reader.setAutoCommit(false);
            try (Statement statement = reader.createStatement()) {
                statement.executeQuery("SELECT seen FROM lock_timeout_probe");
            }

            Flyway blocked = flyway("classpath:db/locktest/probe", "classpath:db/locktest/blocked");
            long startedAt = System.nanoTime();
            FlywayException failure = catchThrowableOfType(FlywayException.class, blocked::migrate);
            Duration waited = Duration.ofNanos(System.nanoTime() - startedAt);

            assertThat(failure).as("잠금을 기다리다 포기해야 한다").isNotNull();
            assertThat(sqlStateOf(failure)).isEqualTo("55P03");
            assertThat(waited).isBetween(Duration.ofSeconds(2), Duration.ofSeconds(15));
            assertThat(queryString("SELECT count(*) FROM flyway_schema_history WHERE version = '9001'")).isEqualTo("0");
            assertThat(queryString("SELECT count(*) FROM information_schema.columns "
                    + "WHERE table_name = 'lock_timeout_probe' AND column_name = 'note'")).isEqualTo("0");
            assertThat(lockTimeoutOfEveryPooledConnection()).containsOnly("0");

            // 3. 잠금이 풀리면 같은 마이그레이션이 그대로 적용된다.
            reader.rollback();
            blocked.migrate();
        }

        assertThat(queryString("SELECT count(*) FROM flyway_schema_history WHERE version = '9001' AND success")).isEqualTo("1");
    }

    private static HikariDataSource openPool() {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        dataSource.setMaximumPoolSize(POOL_SIZE);
        return dataSource;
    }

    @Test
    void migrationFolderHoldsOnlyVersionedFiles() throws IOException {
        // 홈서버 배포기는 jar의 db/migration에 V숫자__이름.sql 말고 다른 파일이 있으면 릴리스를 거부한다.
        // 콜백 같은 파일을 이 폴더에 넣으면 CI는 통과하고 배포에서 막힌다. 그 실수를 여기서 잡는다.
        Resource[] files = new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/*");
        assertThat(files).isNotEmpty();
        assertThat(files).allSatisfy(file ->
                assertThat(file.getFilename()).matches("V[1-9][0-9]{0,5}__[A-Za-z0-9_]+\\.sql"));
    }

    /** 앱이 실제로 쓰는 위치. 설정에서 콜백 위치가 빠지면 첫 단언(기본 제한)이 실패한다. */
    private static List<String> appLocations() {
        try {
            Object configured = new YamlPropertySourceLoader()
                    .load("application", new ClassPathResource("application.yml")).get(0)
                    .getProperty("spring.flyway.locations");
            return List.of(String.valueOf(configured).split(","));
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static Flyway flyway(String... extraLocations) {
        List<String> locations = new ArrayList<>(appLocations());
        locations.addAll(List.of(extraLocations));
        return Flyway.configure()
                .dataSource(pool)
                .locations(locations.toArray(String[]::new))
                .load();
    }

    private static String sqlStateOf(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException) {
                return sqlException.getSQLState();
            }
        }
        return null;
    }

    private static String queryString(String sql) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            resultSet.next();
            return resultSet.getString(1);
        }
    }

    /** 풀의 연결을 한꺼번에 모두 빌려, Flyway가 어느 연결을 썼든 빠짐없이 본다. */
    private static List<String> lockTimeoutOfEveryPooledConnection() throws SQLException {
        List<Connection> borrowed = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        try {
            for (int i = 0; i < POOL_SIZE; i++) {
                borrowed.add(pool.getConnection());
            }
            for (Connection connection : borrowed) {
                try (Statement statement = connection.createStatement();
                     ResultSet resultSet = statement.executeQuery("SHOW lock_timeout")) {
                    resultSet.next();
                    seen.add(resultSet.getString(1));
                }
            }
        } finally {
            for (Connection connection : borrowed) {
                connection.close();
            }
        }
        return seen;
    }
}
