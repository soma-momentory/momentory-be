package com.momentory.auth.kakao.application;

import com.momentory.MomentoryApplication;
import com.momentory.auth.kakao.infrastructure.KakaoApiClient;
import com.momentory.auth.kakao.infrastructure.KakaoApiErrorCode;
import com.momentory.auth.kakao.infrastructure.KakaoApiException;
import com.momentory.auth.security.JwtProperties;
import com.momentory.auth.token.domain.RefreshToken;
import com.momentory.auth.token.infrastructure.RefreshTokenRepository;
import com.momentory.user.domain.OAuthProvider;
import com.momentory.user.domain.User;
import com.momentory.user.infrastructure.OAuthAccountRepository;
import com.momentory.user.infrastructure.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

@SpringBootTest(
        classes = MomentoryApplication.class,
        properties = {
                "JWT_SECRET=JZP9amP0y2bXk2LG9f9piS5jH3vK9B5w7qxgEriqMA4=",
                "JWT_REFRESH_EXPIRATION=30d",
                "KAKAO_APP_ID=123456789"
        }
)
@Import(KakaoLoginServiceIntegrationTest.KakaoApiClientTestConfiguration.class)
@Testcontainers(disabledWithoutDocker = true)
@ExtendWith(OutputCaptureExtension.class)
class KakaoLoginServiceIntegrationTest {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg17")
    );

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private KakaoLoginService kakaoLoginService;

    @Autowired
    private KakaoApiClient kakaoApiClient;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private OAuthAccountRepository oauthAccountRepository;

    @Autowired
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private JwtProperties jwtProperties;

    @Autowired
    private OAuthAccountRegistrationService registrationService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void cleanUp() {
        reset(kakaoApiClient);
        refreshTokenRepository.deleteAllInBatch();
        oauthAccountRepository.deleteAllInBatch();
        userRepository.deleteAllInBatch();
    }

    @Test
    void createsUserAndOAuthAccountForFirstLogin() {
        givenKakaoUser("1001", "user@example.com");

        KakaoLoginResult result = kakaoLoginService.login("kakao-access-token");

        assertThat(userRepository.count()).isEqualTo(1);
        assertThat(userRepository.findById(result.userId()).orElseThrow().getEmail())
                .isEqualTo("user@example.com");
        assertThat(oauthAccountRepository.findByProviderAndProviderUserId(OAuthProvider.KAKAO, "1001"))
                .hasValueSatisfying(account -> {
                    assertThat(account.getUser().getId()).isEqualTo(result.userId());
                });
        assertThat(result.onboardingRequired()).isTrue();
    }

    @Test
    void reusesExistingUserForExistingOAuthAccount() {
        givenKakaoUser("1001", "user@example.com");
        KakaoLoginResult firstLogin = kakaoLoginService.login("first-token");

        KakaoLoginResult secondLogin = kakaoLoginService.login("second-token");

        assertThat(secondLogin.userId()).isEqualTo(firstLogin.userId());
        assertThat(userRepository.count()).isEqualTo(1);
        assertThat(oauthAccountRepository.count()).isEqualTo(1);
        assertThat(refreshTokenRepository.count()).isEqualTo(2);
    }

    @Test
    void returnsOnboardingNotRequiredForCompletedUser() {
        givenKakaoUser("1001", "user@example.com");
        Long userId = kakaoLoginService.login("first-token").userId();
        User user = userRepository.findById(userId).orElseThrow();
        user.completeOnboarding();
        userRepository.saveAndFlush(user);

        KakaoLoginResult result = kakaoLoginService.login("second-token");

        assertThat(result.onboardingRequired()).isFalse();
    }

    @Test
    void doesNotCreateUserWhenKakaoDoesNotProvideEmail() {
        givenKakaoUser("1001", null);

        assertThatThrownBy(() -> kakaoLoginService.login("kakao-access-token"))
                .isInstanceOf(RuntimeException.class);

        assertThat(userRepository.count()).isZero();
        assertThat(oauthAccountRepository.count()).isZero();
        assertThat(refreshTokenRepository.count()).isZero();
    }

    @Test
    void updatesExistingUsersEmailFromLatestKakaoResponse() {
        givenKakaoUser("1001", "old@example.com");
        Long userId = kakaoLoginService.login("first-token").userId();

        givenKakaoUser("1001", "new@example.com");
        kakaoLoginService.login("second-token");

        assertThat(userRepository.findById(userId).orElseThrow().getEmail())
                .isEqualTo("new@example.com");
    }

    @Test
    void doesNotMergeDifferentKakaoAccountsWithSameEmail() {
        when(kakaoApiClient.getUserInfo("first-token"))
                .thenReturn(new KakaoUserInfo("1001", "shared@example.com"));
        when(kakaoApiClient.getUserInfo("second-token"))
                .thenReturn(new KakaoUserInfo("2002", "shared@example.com"));

        KakaoLoginResult firstLogin = kakaoLoginService.login("first-token");
        KakaoLoginResult secondLogin = kakaoLoginService.login("second-token");

        assertThat(firstLogin.userId()).isNotEqualTo(secondLogin.userId());
        assertThat(userRepository.count()).isEqualTo(2);
        assertThat(oauthAccountRepository.count()).isEqualTo(2);
    }

    @Test
    void issuesAccessAndRefreshTokensAndStoresRefreshTokenHash() throws Exception {
        givenKakaoUser("1001", "user@example.com");
        Instant beforeLogin = Instant.now();

        KakaoLoginResult result = kakaoLoginService.login("kakao-access-token");
        Instant afterLogin = Instant.now();
        RefreshToken refreshToken = onlyRefreshToken();

        assertThat(result.accessToken()).isNotBlank();
        assertThat(result.refreshToken()).isNotBlank();
        assertThat(result.accessTokenExpiresIn()).isEqualTo(jwtProperties.accessTokenExpiration());
        assertThat(refreshToken.getTokenHash()).isNotEqualTo(result.refreshToken());
        assertThat(refreshToken.getTokenHash()).isEqualTo(sha256(result.refreshToken()));
        assertThat(refreshToken.getExpiresAt()).isBetween(
                beforeLogin.plus(jwtProperties.refreshExpiration()),
                afterLogin.plus(jwtProperties.refreshExpiration())
        );
    }

    @Test
    void preventsDuplicateUserForConcurrentFirstLogins() throws Exception {
        CountDownLatch bothRequestsValidated = new CountDownLatch(2);
        when(kakaoApiClient.getUserInfo(anyString())).thenAnswer(invocation -> {
            bothRequestsValidated.countDown();
            if (!bothRequestsValidated.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Concurrent login test did not start both requests.");
            }
            return new KakaoUserInfo("1001", "user@example.com");
        });

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            List<Future<KakaoLoginResult>> logins = executor.invokeAll(List.of(
                    () -> kakaoLoginService.login("first-token"),
                    () -> kakaoLoginService.login("second-token")
            ));
            Long firstUserId = logins.getFirst().get(10, TimeUnit.SECONDS).userId();
            Long secondUserId = logins.get(1).get(10, TimeUnit.SECONDS).userId();

            assertThat(firstUserId).isEqualTo(secondUserId);
        }

        assertThat(userRepository.count()).isEqualTo(1);
        assertThat(oauthAccountRepository.count()).isEqualTo(1);
        assertThat(refreshTokenRepository.count()).isEqualTo(2);
    }

    @Test
    void doesNotPersistUserOrRefreshTokenWhenKakaoValidationFails() {
        when(kakaoApiClient.getUserInfo("invalid-token")).thenThrow(new KakaoApiException(
                KakaoApiErrorCode.INVALID_ACCESS_TOKEN,
                "Kakao access token is invalid."
        ));

        assertThatThrownBy(() -> kakaoLoginService.login("invalid-token"))
                .isInstanceOf(KakaoApiException.class);

        assertThat(userRepository.count()).isZero();
        assertThat(oauthAccountRepository.count()).isZero();
        assertThat(refreshTokenRepository.count()).isZero();
    }

    /**
     * 동시 첫 로그인에서 진 쪽은 유일 제약 위반을 일부러 받는다. PostgreSQL 은 그 오류의
     * 상세에 키 값(소셜 ID)을 실어 보내고 Hibernate 가 오류 문장을 그대로 로그에 남기므로,
     * 드라이버가 상세를 빼는 설정({@code logServerErrorDetail: false})이 꺼지면 이 테스트가 실패한다.
     */
    @Test
    void doesNotLogSocialIdWhenAccountCreationViolatesUniqueConstraint(CapturedOutput output) {
        String socialId = "social-id-must-not-be-logged-7731";
        registrationService.createUserAndAccount(socialId, "first@example.com");

        assertThatThrownBy(() -> registrationService.createUserAndAccount(socialId, "second@example.com"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(exception -> assertThat(messagesOf(exception))
                        .contains("uk_oauth_accounts_provider_provider_user_id")
                        .doesNotContain(socialId));

        // 제약 이름은 남아야 원인을 찾을 수 있다. 값은 남으면 안 된다
        assertThat(output).contains("uk_oauth_accounts_provider_provider_user_id");
        assertThat(output).doesNotContain(socialId);
    }

    /** CHECK 위반의 상세에는 실패한 행 전체가 실린다. 일기 표라면 본문이 그대로 들어간다. */
    @Test
    void doesNotExposeFailingRowWhenCheckConstraintIsViolated(CapturedOutput output) {
        User user = userRepository.saveAndFlush(User.create());
        String diaryBody = "diary-body-must-not-be-logged-4409";

        try {
            assertThatThrownBy(() -> jdbcTemplate.update("""
                    INSERT INTO diaries (user_id, original, primary_emotion, emotion_classification_changed)
                    VALUES (?, ?, 'CALM', TRUE)
                    """, user.getId(), diaryBody))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .satisfies(exception -> assertThat(messagesOf(exception))
                            .contains("ck_diary_emotion_change_snapshot")
                            .doesNotContain(diaryBody));
        } finally {
            jdbcTemplate.update("DELETE FROM diaries WHERE user_id = ?", user.getId());
        }

        assertThat(output).doesNotContain(diaryBody);
    }

    private String messagesOf(Throwable throwable) {
        StringBuilder messages = new StringBuilder();
        for (Throwable current = throwable; current != null; current = current.getCause()) {
            messages.append(current.getMessage()).append('\n');
        }
        return messages.toString();
    }

    private void givenKakaoUser(String providerUserId, String email) {
        when(kakaoApiClient.getUserInfo(anyString()))
                .thenReturn(new KakaoUserInfo(providerUserId, email));
    }

    private RefreshToken onlyRefreshToken() {
        return refreshTokenRepository.findAll().getFirst();
    }

    private String sha256(String value) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class KakaoApiClientTestConfiguration {

        @Bean
        @Primary
        KakaoApiClient mockKakaoApiClient() {
            return org.mockito.Mockito.mock(KakaoApiClient.class);
        }
    }
}
