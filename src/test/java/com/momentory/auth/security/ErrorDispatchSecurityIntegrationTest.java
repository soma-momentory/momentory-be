package com.momentory.auth.security;

import com.momentory.auth.token.application.AccessTokenIssuer;
import com.momentory.auth.token.infrastructure.RefreshTokenRepository;
import com.momentory.user.domain.UserRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/**
 * 처리되지 않은 오류가 서블릿 컨테이너의 오류 재진입({@code /error})을 거친 뒤에도
 * 실제 상태 코드로 나가는지 확인한다.
 *
 * <p>이 저장소의 다른 HTTP 테스트와 달리 실제 포트로 서버를 띄운다. MockMvc에는 컨테이너가 없어
 * 오류 재진입이 일어나지 않으므로, 토큰 없는 공개 경로의 500이 401로 덮이던 문제를 잡지 못한다.
 * 인증이 필요한 경로의 401과 403이 그대로라는 것도 같은 조건에서 함께 고정한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "JWT_SECRET=JZP9amP0y2bXk2LG9f9piS5jH3vK9B5w7qxgEriqMA4=",
        "JWT_REFRESH_EXPIRATION=30d",
        "KAKAO_APP_ID=123456789"
})
@Import(AuthenticationTestConfiguration.class)
@Testcontainers(disabledWithoutDocker = true)
class ErrorDispatchSecurityIntegrationTest {

    private static final String REISSUE_PATH = "/api/v1/auth/reissue";
    private static final String REISSUE_BODY = "{\"refreshToken\":\"any-refresh-token\"}";
    private static final String INTERNAL_DETAIL = AuthenticationTestController.BOOM_MESSAGE;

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

    @MockitoSpyBean
    private RefreshTokenRepository refreshTokenRepository;

    @Autowired
    private AccessTokenIssuer accessTokenIssuer;

    @Value("${local.server.port}")
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @AfterEach
    void resetSpy() {
        reset(refreshTokenRepository);
    }

    @Test
    void reissueServerErrorIsReportedAs500NotAsDeadToken() throws Exception {
        failTokenLookup();

        HttpResponse<String> response = post(REISSUE_PATH, "application/json", REISSUE_BODY);

        // 앱은 재발급의 401을 죽은 토큰으로 읽어 세션을 지운다. 서버 오류는 5xx로 나가야 한다.
        assertThat(response.statusCode()).isEqualTo(500);
        assertNoInternalDetail(response);
    }

    @Test
    void logoutServerErrorIsReportedAs500() throws Exception {
        failTokenLookup();

        HttpResponse<String> response = post("/api/v1/auth/logout", "application/json", REISSUE_BODY);

        assertThat(response.statusCode()).isEqualTo(500);
        assertNoInternalDetail(response);
    }

    @Test
    void publicPathKeepsItsOwnErrorCodes() throws Exception {
        HttpResponse<String> invalidToken = post(REISSUE_PATH, "application/json", REISSUE_BODY);
        assertThat(invalidToken.statusCode()).isEqualTo(401);
        assertThat(invalidToken.body()).contains("\"code\":\"REFRESH_TOKEN_INVALID\"");

        HttpResponse<String> missingField = post(REISSUE_PATH, "application/json", "{}");
        assertThat(missingField.statusCode()).isEqualTo(400);
        assertThat(missingField.body()).contains("\"code\":\"INVALID_REQUEST\"");
    }

    @Test
    void publicPathReportsNotFoundMethodAndMediaTypeErrorsWithTheirOwnStatus() throws Exception {
        assertThat(post("/api/v1/auth/no-such-endpoint", "application/json", REISSUE_BODY).statusCode())
                .isEqualTo(404);
        assertThat(get(REISSUE_PATH, null).statusCode()).isEqualTo(405);
        assertThat(post(REISSUE_PATH, "text/plain", "plain").statusCode()).isEqualTo(415);
    }

    @Test
    void protectedPathWithoutTokenStillRequiresAuthentication() throws Exception {
        // 마지막 둘은 오류 재진입 허용이 우회로가 되지 않는다는 확인이다. 예외를 던지는 핸들러는
        // 실행되지 않아야 하고, /error를 밖에서 직접 불러도 열리지 않아야 한다.
        for (String path : new String[] {
                "/test-auth/me", "/api/v1/users/me", "/api/v1/no-such-endpoint", "/test-auth/boom", "/error"
        }) {
            HttpResponse<String> response = get(path, null);

            assertThat(response.statusCode()).as(path).isEqualTo(401);
            assertThat(response.body()).as(path).contains("\"code\":\"AUTHENTICATION_REQUIRED\"");
        }
    }

    @Test
    void invalidTokenStillRequiresAuthentication() throws Exception {
        HttpResponse<String> response = get("/test-auth/me", "not-a-jwt");

        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body()).contains("\"code\":\"AUTHENTICATION_REQUIRED\"");
    }

    @Test
    void insufficientRoleIsStillForbidden() throws Exception {
        HttpResponse<String> response = get("/test-auth/admin", accessTokenIssuer.issueAccessToken(42L, UserRole.USER));

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("\"code\":\"ACCESS_DENIED\"");
    }

    @Test
    void authenticatedServerErrorStays500WithoutInternalDetail() throws Exception {
        HttpResponse<String> response = get("/test-auth/boom", accessTokenIssuer.issueAccessToken(42L, UserRole.USER));

        assertThat(response.statusCode()).isEqualTo(500);
        assertNoInternalDetail(response);
    }

    private void failTokenLookup() {
        doThrow(new IllegalStateException(INTERNAL_DETAIL))
                .when(refreshTokenRepository).findByTokenHashForUpdate(anyString());
    }

    private void assertNoInternalDetail(HttpResponse<String> response) {
        assertThat(response.body())
                .doesNotContain(INTERNAL_DETAIL)
                .doesNotContain("Exception")
                .doesNotContain("\"trace\"")
                .doesNotContain("\"message\"")
                .doesNotContain("com.momentory");
    }

    private HttpResponse<String> get(String path, String accessToken) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).GET();
        if (accessToken != null) {
            request.header("Authorization", "Bearer " + accessToken);
        }
        return httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String contentType, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }
}
