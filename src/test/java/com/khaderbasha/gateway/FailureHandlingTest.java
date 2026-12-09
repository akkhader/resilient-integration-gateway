package com.khaderbasha.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.Test;

class FailureHandlingTest extends GatewayIntegrationTest {

    private static final String SUBMIT_PATH = "/v1/shipments";

    @Test
    void parksExhaustedSubmissionInDeadLetterQueue() throws Exception {
        DOWNSTREAM.stubFor(returnsServerError());

        String shipmentId = JsonPath.read(submit("key-dlq", "SHP-3001")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason", containsString("UNAVAILABLE")))
                .andExpect(jsonPath("$.failureReason", containsString("HTTP 503")))
                .andReturn().getResponse().getContentAsString(), "$.shipmentId");

        DOWNSTREAM.verify(3, postRequestedFor(urlEqualTo(SUBMIT_PATH)));

        mvc.perform(get("/api/dead-letters"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].shipmentId").value(shipmentId))
                .andExpect(jsonPath("$[0].failures").value(1))
                .andExpect(jsonPath("$[0].reason", containsString("HTTP 503")));

        mvc.perform(get("/api/shipments/{id}", shipmentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));
    }

    @Test
    void replayAfterDeadLetterClearsTheFailureOnSuccess() throws Exception {
        DOWNSTREAM.stubFor(returnsServerError());
        String shipmentId = JsonPath.read(submit("key-replay", "SHP-3002")
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andReturn().getResponse().getContentAsString(), "$.shipmentId");

        DOWNSTREAM.resetAll();
        DOWNSTREAM.stubFor(acceptsSubmission());

        replay(shipmentId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.downstreamReference").value("PARTNER-ACK-1"));

        mvc.perform(get("/api/dead-letters"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        DOWNSTREAM.verify(1, postRequestedFor(urlEqualTo(SUBMIT_PATH)));
        assertThat(deadLetters.count()).isZero();
    }

    @Test
    void doesNotRetryClientErrors() throws Exception {
        DOWNSTREAM.stubFor(post(urlEqualTo(SUBMIT_PATH))
                .willReturn(aResponse()
                        .withStatus(400)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"error":"invalid consignment reference"}
                                """)));

        submit("key-rejected", "SHP-3003")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason", containsString("REJECTED")))
                .andExpect(jsonPath("$.failureReason", containsString("HTTP 400")));

        DOWNSTREAM.verify(1, postRequestedFor(urlEqualTo(SUBMIT_PATH)));
    }

    @Test
    void stopsCallingPartnerWhenCircuitIsOpen() throws Exception {
        DOWNSTREAM.stubFor(returnsServerError());

        submit("key-cb-1", "SHP-4001").andExpect(jsonPath("$.status").value("FAILED"));
        submit("key-cb-2", "SHP-4002").andExpect(jsonPath("$.status").value("FAILED"));

        // Three attempts per submission, but the fifth failure trips the breaker, so the last
        // retry is rejected locally instead of becoming a sixth call.
        DOWNSTREAM.verify(5, postRequestedFor(urlEqualTo(SUBMIT_PATH)));
        assertThat(circuitBreakers.circuitBreaker("downstream").getState())
                .isEqualTo(CircuitBreaker.State.OPEN);

        submit("key-cb-3", "SHP-4003")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason", containsString("CIRCUIT_OPEN")));

        assertThat(DOWNSTREAM.findAll(postRequestedFor(urlEqualTo(SUBMIT_PATH)))).hasSize(5);
        assertThat(deadLetters.count()).isEqualTo(3);
    }
}