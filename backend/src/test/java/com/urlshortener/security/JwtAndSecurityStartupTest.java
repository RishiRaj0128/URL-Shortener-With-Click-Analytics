package com.urlshortener.security;

import com.urlshortener.config.JwtConfiguration;
import com.urlshortener.util.IpHashUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies fail-fast JWT/HMAC startup validation and stateless JWT endpoint protection
 * after removing hardcoded secret and spring.security.user defaults.
 */
@SpringBootTest
@TestPropertySource(properties = {
    "spring.datasource.url=jdbc:h2:mem:securitytest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.username=sa",
    "spring.datasource.password=",
    "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
    "spring.jpa.hibernate.ddl-auto=create-drop",
    "spring.flyway.enabled=false",
    "spring.cache.type=simple",
    "app.queue.impl=memory",
    "app.jwt.secret=test-only-security-startup-jwt-secret-min-32-bytes"
})
class JwtAndSecurityStartupTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private Environment environment;

    @Test
    @DisplayName("Missing app.jwt.secret fails JwtConfiguration context startup")
    void shouldFailStartupWhenJwtSecretMissing() {
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(JwtConfiguration.class);
            assertThrows(BeanCreationException.class, ctx::refresh);
        }
    }

    @Test
    @DisplayName("Rejected trivial JWT secret must not be echoed in exception message")
    void shouldNotEchoProhibitedSecretInException() {
        String trivial = "12345678901234567890123456789012";
        IllegalStateException ex = assertThrows(
            IllegalStateException.class,
            () -> JwtConfiguration.validateJwtSecret(trivial)
        );
        assertFalse(ex.getMessage().contains(trivial),
            "Exception message must never echo secret material");
    }

    @Test
    @DisplayName("IpHashUtil rejects null or blank secret on startup")
    void shouldRejectBlankIpHashSecret() {
        assertThrows(IllegalStateException.class, () -> new IpHashUtil(null, "salt-v1"));
        assertThrows(IllegalStateException.class, () -> new IpHashUtil("   ", "salt-v1"));
    }

    @Test
    @DisplayName("Default spring.security.user credentials are not configured")
    void shouldNotConfigureDefaultSpringSecurityUser() {
        assertNull(environment.getProperty("spring.security.user.name"));
        assertNull(environment.getProperty("spring.security.user.password"));
    }

    @Test
    @DisplayName("Protected endpoints reject unauthenticated and Basic admin:admin requests with 401")
    void shouldRejectUnauthenticatedAndBasicAuthRequests() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context)
            .apply(SecurityMockMvcConfigurers.springSecurity())
            .build();

        String basicAdmin = "Basic " + Base64.getEncoder()
            .encodeToString("admin:admin".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(get("/api/urls")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/urls").header("Authorization", basicAdmin)).andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/shorten")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"originalUrl\":\"https://example.com\"}"))
            .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/shorten")
                .header("Authorization", basicAdmin)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"originalUrl\":\"https://example.com\"}"))
            .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/analytics/sample")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/analytics/sample").header("Authorization", basicAdmin)).andExpect(status().isUnauthorized());
    }
}
