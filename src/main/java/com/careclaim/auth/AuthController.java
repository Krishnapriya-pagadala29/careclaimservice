package com.careclaim.auth;

import java.time.Duration;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
class AuthController {
    private static final String REFRESH = "careclaim_refresh";
    private final AuthService auth;
    private final boolean secure;

    AuthController(AuthService auth, @Value("${careclaim.auth.secure-cookies:true}") boolean secure) {
        this.auth = auth;
        this.secure = secure;
    }

    @GetMapping("/csrf")
    CsrfToken csrf(CsrfToken token) {
        return token;
    }

    @PostMapping("/login")
    ResponseEntity<AuthService.Session> login(@Valid @RequestBody Credentials credentials) {
        return respond(auth.login(credentials.email(), credentials.password()));
    }

    @PostMapping("/refresh")
    ResponseEntity<AuthService.Session> refresh(@CookieValue(name = REFRESH, required = false) String token) {
        return respond(auth.refresh(token));
    }

    @PostMapping("/logout")
    ResponseEntity<Void> logout(@CookieValue(name = REFRESH, required = false) String token) {
        auth.logout(token);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO)).build();
    }

    private ResponseEntity<AuthService.Session> respond(AuthService.Login result) {
        return ResponseEntity.ok()
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .header(HttpHeaders.SET_COOKIE, cookie(result.refreshToken(), Duration.ofDays(7)))
            .body(result.session());
    }

    private String cookie(String value, Duration age) {
        return ResponseCookie.from(REFRESH, value).httpOnly(true).secure(secure).sameSite("Strict")
            .path("/api/auth").maxAge(age).build().toString();
    }

    record Credentials(@NotBlank @Email @Size(max = 254) String email,
                       @NotBlank @Size(max = 72) String password) {}
}
