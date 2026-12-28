package com.campusslot;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class Phase1FoundationIntegrationTest extends AbstractIntegrationTest {

    @Test
    void openApiAndSwaggerUiAreAccessible() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").exists());
        mockMvc.perform(get("/swagger-ui/index.html"))
                .andExpect(status().isOk());
    }

    @Test
    void campusAppCannotExecuteDdl() {
        assertThatThrownBy(() -> jdbcTemplate.execute("CREATE TABLE unauthorized_test (id INT)"))
                .isInstanceOf(DataAccessException.class)
                .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));

        assertThatThrownBy(() -> jdbcTemplate.execute("DROP TABLE audit_events"))
                .isInstanceOf(DataAccessException.class)
                .satisfies(ex -> assertThat(extractSqlState(ex)).isIn("42501"));
    }

    @Test
    void authRegisterLoginRefreshRotationReuseRevocationAndLogout() throws Exception {
        String email = "alice." + UUID.randomUUID().toString().substring(0, 8) + "@vnrvjiet.in";

        // Rejects non-campus email domain
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", "outsider@gmail.com",
                                "password", "TestPass@123",
                                "fullName", "Outsider"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        // Registers student with case-normalized email
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", email.toUpperCase(),
                                "password", "TestPass@123",
                                "fullName", "Alice Test",
                                "department", "CSE"
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("STUDENT"))
                .andExpect(jsonPath("$.email").value(email));

        // Login returns access token and refresh cookie
        MvcResult loginRes = loginResult(email, "TestPass@123");
        Cookie initialRefresh = loginRes.getResponse().getCookie("campusslot_refresh");
        assertThat(initialRefresh).isNotNull();
        assertThat(initialRefresh.isHttpOnly()).isTrue();

        // Refresh rotates token
        MvcResult refreshRes = mockMvc.perform(post("/api/v1/auth/refresh").cookie(initialRefresh))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andReturn();
        Cookie rotatedRefresh = refreshRes.getResponse().getCookie("campusslot_refresh");
        assertThat(rotatedRefresh).isNotNull();
        assertThat(rotatedRefresh.getValue()).isNotEqualTo(initialRefresh.getValue());

        // Presenting old rotated token triggers reuse detection and revokes chain
        mockMvc.perform(post("/api/v1/auth/refresh").cookie(initialRefresh))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("AUTHENTICATION_FAILED"));

        // The newer rotated token is now also revoked!
        mockMvc.perform(post("/api/v1/auth/refresh").cookie(rotatedRefresh))
                .andExpect(status().isUnauthorized());

        // Re-login and logout cleanly
        MvcResult loginAgain = loginResult(email, "TestPass@123");
        Cookie newCookie = loginAgain.getResponse().getCookie("campusslot_refresh");
        mockMvc.perform(post("/api/v1/auth/logout").cookie(newCookie))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/api/v1/auth/refresh").cookie(newCookie))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void rbacEnforcesAdminBoundariesAndBookableFiltering() throws Exception {
        String studentToken = loginAndGetAccessToken("student@vnrvjiet.in", "Campus@123");
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");

        // Student cannot access admin endpoints
        mockMvc.perform(post("/api/v1/admin/resources")
                        .header("Authorization", "Bearer " + studentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "code", "HACK-1",
                                "name", "Hacked",
                                "resourceType", "CLASSROOM",
                                "capacity", 10
                        ))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // Student bookableOnly=true returns only LAB_SEAT and STUDY_ROOM
        MvcResult studentResources = mockMvc.perform(get("/api/v1/resources")
                        .header("Authorization", "Bearer " + studentToken)
                        .param("bookableOnly", "true")
                        .param("size", "50"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode items = objectMapper.readTree(studentResources.getResponse().getContentAsString()).get("items");
        assertThat(items.size()).isGreaterThan(0);
        for (JsonNode item : items) {
            assertThat(item.get("resourceType").asText()).isIn("LAB_SEAT", "STUDY_ROOM");
        }

        // Student bookableOnly=false can browse full directory including LAB
        mockMvc.perform(get("/api/v1/resources")
                        .header("Authorization", "Bearer " + studentToken)
                        .param("bookableOnly", "false")
                        .param("type", "LAB")
                        .param("size", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.code == 'CSE-LAB-302')]").exists())
                .andExpect(jsonPath("$.items[?(@.code == 'ECE-LAB-201')]").exists());

        // Admin amenity containment query works
        mockMvc.perform(get("/api/v1/resources")
                        .header("Authorization", "Bearer " + adminToken)
                        .param("type", "LAB")
                        .param("amenity", "projector")
                        .param("amenity", "computers")
                        .param("size", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.code == 'CSE-LAB-302')]").exists())
                .andExpect(jsonPath("$.items[?(@.code == 'ECE-LAB-201')]").doesNotExist());

        // Last active admin cannot demote themselves
        Long adminId = jdbcTemplate.queryForObject("SELECT id FROM users WHERE email = 'admin@vnrvjiet.in'", Long.class);
        mockMvc.perform(patch("/api/v1/admin/users/" + adminId + "/role")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("role", "FACULTY"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("LAST_ADMIN_DEMOTION"));
    }

    private String extractSqlState(Throwable ex) {
        Throwable curr = ex;
        while (curr != null) {
            if (curr instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
                return sqlEx.getSQLState();
            }
            curr = curr.getCause();
        }
        return null;
    }
}
