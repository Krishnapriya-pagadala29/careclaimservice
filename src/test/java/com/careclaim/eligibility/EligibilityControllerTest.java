package com.careclaim.eligibility;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import com.careclaim.common.security.SecurityConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(EligibilityController.class)
@Import(SecurityConfiguration.class)
class EligibilityControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean EligibilityService eligibility;
    @MockitoBean JdbcClient db;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        registry.add("JWT_SECRET_BASE64", () -> Base64.getEncoder().encodeToString(secret));
    }

    @Test
    void deniesMemberBeforeEvaluatingEligibility() throws Exception {
        mvc.perform(post("/api/eligibility").with(jwt().authorities(new SimpleGrantedAuthority("ROLE_MEMBER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                    {"memberNumber":"M-DEMO-001","providerId":"aca94104-2024-4090-8b6a-b58a67c4b13f",
                    "procedureCode":"CC-101","serviceDate":"2026-01-13"}
                    """))
            .andExpect(status().isForbidden());
        verifyNoInteractions(eligibility);
    }

    @Test
    void providerReceivesStructuredValidationErrorsBeforeAccessCheck() throws Exception {
        mvc.perform(post("/api/eligibility").with(jwt().jwt(value -> value.subject(UUID.randomUUID().toString()))
                .authorities(new SimpleGrantedAuthority("ROLE_PROVIDER")))
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
            .andExpect(jsonPath("$.fields.providerId").isNotEmpty());
        verifyNoInteractions(eligibility);
    }
}
