package com.campusslot;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SmartSearchFaultToleranceIntegrationTest extends AbstractIntegrationTest {

    private static final WireMockServer WIREMOCK = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        WIREMOCK.start();
    }

    @AfterAll
    static void stopWireMock() {
        WIREMOCK.stop();
    }

    @DynamicPropertySource
    static void aiParserProps(DynamicPropertyRegistry registry) {
        registry.add("campusslot.ai-parser.base-url", WIREMOCK::baseUrl);
        registry.add("campusslot.ai-parser.timeout-ms", () -> "1500");
    }

    @BeforeEach
    void resetStubs() {
        WIREMOCK.resetAll();
    }

    @Test
    void smartSearchHappyPathReturnsParsedFiltersAndFilteredResources() throws Exception {
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");

        WIREMOCK.stubFor(WireMock.post(urlEqualTo("/v1/parse-search"))
                .withHeader("X-Internal-Token", equalTo("test-internal-parser-token"))
                .withHeader("X-Request-Id", matching(".+"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "resource_type": "LAB",
                                  "min_capacity": 30,
                                  "amenities": ["projector", "computers"],
                                  "start_time": "2027-01-12T14:00:00+05:30",
                                  "end_time": "2027-01-12T16:00:00+05:30",
                                  "warnings": ["ambiguous_relative_date: example"]
                                }
                                """)));

        mockMvc.perform(post("/api/v1/resources/smart-search")
                        .header("Authorization", "Bearer " + facultyToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("query", "lab with 30 PCs and projector"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fallbackUsed").value(false))
                .andExpect(jsonPath("$.parsedFilters.resourceType").value("LAB"))
                .andExpect(jsonPath("$.parsedFilters.minCapacity").value(30))
                .andExpect(jsonPath("$.results[?(@.code == 'CSE-LAB-302')]").exists())
                .andExpect(jsonPath("$.warnings[0]").value("ambiguous_relative_date: example"));
    }

    @Test
    void smartSearchReturnsGroupedLabsForStudentAndEnforcesRbacOnSeminarHall() throws Exception {
        String studentToken = loginAndGetAccessToken("student@vnrvjiet.in", "Campus@123");

        // Student searching for a LAB gets grouped LAB cards (with free seats), never loose seats
        WIREMOCK.stubFor(WireMock.post(urlEqualTo("/v1/parse-search"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "resource_type": "LAB",
                                  "min_capacity": 30,
                                  "amenities": ["projector"],
                                  "start_time": null,
                                  "end_time": null,
                                  "warnings": []
                                }
                                """)));

        mockMvc.perform(post("/api/v1/resources/smart-search")
                        .header("Authorization", "Bearer " + studentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("query", "lab with projector"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fallbackUsed").value(false))
                .andExpect(jsonPath("$.results[?(@.code == 'CSE-LAB-302')]").exists());

        // Student searching for a SEMINAR_HALL gets role_not_permitted_for_type warning
        WIREMOCK.resetAll();
        WIREMOCK.stubFor(WireMock.post(urlEqualTo("/v1/parse-search"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "resource_type": "SEMINAR_HALL",
                                  "min_capacity": 100,
                                  "amenities": [],
                                  "start_time": null,
                                  "end_time": null,
                                  "warnings": []
                                }
                                """)));

        mockMvc.perform(post("/api/v1/resources/smart-search")
                        .header("Authorization", "Bearer " + studentToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("query", "seminar hall for 100"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fallbackUsed").value(false))
                .andExpect(jsonPath("$.results.length()").value(0))
                .andExpect(jsonPath("$.warnings[0]").value("role_not_permitted_for_type: SEMINAR_HALL"));
    }

    @Test
    void smartSearchFallsBackWithinTimeoutBudgetOnSlowParser() throws Exception {
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");

        WIREMOCK.stubFor(WireMock.post(urlEqualTo("/v1/parse-search"))
                .willReturn(aResponse()
                        .withFixedDelay(3000)
                        .withHeader("Content-Type", "application/json")
                        .withBody("{}")));

        long startedNs = System.nanoTime();
        mockMvc.perform(post("/api/v1/resources/smart-search")
                        .header("Authorization", "Bearer " + facultyToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("query", "projector"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fallbackUsed").value(true))
                .andExpect(jsonPath("$.parsedFilters").isEmpty())
                .andExpect(jsonPath("$.warnings[0]").value("ai_parser_unavailable_fallback_used"))
                .andExpect(jsonPath("$.results[?(@.code == 'CSE-LAB-302')]").exists());

        long elapsedMs = (System.nanoTime() - startedNs) / 1_000_000;
        assertThat(elapsedMs).isLessThan(2600L);
    }

    @Test
    void smartSearchFallsBackOn503AndMalformedJson() throws Exception {
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");

        WIREMOCK.stubFor(WireMock.post(urlEqualTo("/v1/parse-search"))
                .willReturn(aResponse().withStatus(503)));

        mockMvc.perform(post("/api/v1/resources/smart-search")
                        .header("Authorization", "Bearer " + facultyToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("query", "projector"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fallbackUsed").value(true));

        WIREMOCK.stubFor(WireMock.post(urlEqualTo("/v1/parse-search"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("not valid json {{{")));

        mockMvc.perform(post("/api/v1/resources/smart-search")
                        .header("Authorization", "Bearer " + facultyToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("query", "projector"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fallbackUsed").value(true));
    }
}
