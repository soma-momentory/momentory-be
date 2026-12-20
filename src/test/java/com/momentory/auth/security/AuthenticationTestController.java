package com.momentory.auth.security;

import com.momentory.auth.security.LoginPrincipal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AuthenticationTestController {

    static final String BOOM_MESSAGE = "internal-detail-must-not-leak";

    @GetMapping("/test-auth/me")
    TestResponse me(@Login LoginPrincipal principal) {
        return new TestResponse(principal.userId(), principal.role().name());
    }

    @PreAuthorize("hasRole('ADMIN')")
    @GetMapping("/test-auth/admin")
    TestResponse admin(@Login LoginPrincipal principal) {
        return new TestResponse(principal.userId(), principal.role().name());
    }

    /** 인증을 통과한 뒤 처리되지 않은 예외가 나는 경우를 재현한다. */
    @GetMapping("/test-auth/boom")
    TestResponse boom(@Login LoginPrincipal principal) {
        throw new IllegalStateException(BOOM_MESSAGE);
    }

    record TestResponse(Long userId, String role) {
    }
}
