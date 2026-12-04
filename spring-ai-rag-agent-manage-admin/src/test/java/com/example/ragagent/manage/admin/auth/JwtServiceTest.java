package com.example.ragagent.manage.admin.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;

@SpringBootTest
@ActiveProfiles("test")
class JwtServiceTest {

    @Autowired
    private JwtService jwtService;

    @Test
    void roundTripCarriesUidRoleJti() {
        String token = jwtService.generate(42L, "ADMIN");
        Claims claims = jwtService.parse(token);
        assertThat(claims.get("uid", Long.class)).isEqualTo(42L);
        assertThat(claims.get("role", String.class)).isEqualTo("ADMIN");
        assertThat(jwtService.jti(claims)).isNotBlank();
    }

    @Test
    void expiredTokenThrows() {
        String expired = jwtService.generateForTest(1L, "USER", Duration.ofSeconds(-10));
        assertThatThrownBy(() -> jwtService.parse(expired))
                .isInstanceOf(JwtException.class);
    }
}
