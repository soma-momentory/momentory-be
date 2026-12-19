package com.momentory.auth.apple.application;

import com.momentory.auth.apple.infrastructure.AppleIdentityTokenVerifier;
import com.momentory.auth.apple.infrastructure.AppleTokenClient;
import org.springframework.stereotype.Service;

@Service
public class AppleLoginService {

    private final AppleIdentityTokenVerifier identityTokenVerifier;
    private final AppleTokenClient tokenClient;
    private final AppleLoginTransactionService transactionService;

    public AppleLoginService(
            AppleIdentityTokenVerifier identityTokenVerifier,
            AppleTokenClient tokenClient,
            AppleLoginTransactionService transactionService
    ) {
        this.identityTokenVerifier = identityTokenVerifier;
        this.tokenClient = tokenClient;
        this.transactionService = transactionService;
    }

    /**
     * <b>Apple 을 부르는 두 호출은 모두 트랜잭션 밖이다.</b> 서명 검증(JWKS)과 탈퇴용
     * refresh token 교환을 기다리는 동안(연결 3초, 읽기 5초) DB 커넥션을 쥐고 있으면,
     * Apple 이 느려질 때 로그인 몇 건이 풀을 다 묶는다. 교환 결과는 문자열 하나라
     * 밖에서 받아 넘겨도 저장은 로그인과 한 트랜잭션에 남는다.
     *
     * <p>교환은 실패해도 {@code null} 이 올 뿐 로그인을 막지 않는다({@link AppleTokenClient}).
     */
    public AppleLoginResult login(String identityToken, String nonce, String authorizationCode) {
        AppleUserInfo appleUserInfo = identityTokenVerifier.verify(identityToken, nonce);
        String appleRefreshToken = tokenClient.exchangeRefreshToken(authorizationCode);
        return transactionService.login(appleUserInfo, appleRefreshToken);
    }
}
