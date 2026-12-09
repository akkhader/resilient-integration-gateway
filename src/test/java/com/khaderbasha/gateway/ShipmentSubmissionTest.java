package com.khaderbasha.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

class ShipmentSubmissionTest extends GatewayIntegrationTest {

    private static final String SUBMIT_PATH = "/v1/shipments";

    @Test
    void acceptsOnceAndAnswersRepeatsFromLocalState() throws Exception {
        DOWNSTREAM.stubFor(acceptsSubmission());

        MvcResult first = submit("key-happy", "SHP-1001", "corr-happy")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.downstreamReference").value("PARTNER-ACK-1"))
                .andExpect(jsonPath("$.duplicate").value(false))
                .andExpect(header().string("X-Correlation-Id", "corr-happy"))
                .andReturn();

        String shipmentId = JsonPath.read(first.getResponse().getContentAsString(), "$.shipmentId");

        submit("key-happy", "SHP-1001")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shipmentId").value(shipmentId))
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.duplicate").value(true));

        DOWNSTREAM.verify(1, postRequestedFor(urlEqualTo(SUBMIT_PATH))
                .withHeader("Idempotency-Key", equalTo("key-happy"))
                .withHeader("X-Correlation-Id", equalTo("corr-happy")));

        mvc.perform(get("/api/shipments/{id}", shipmentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
    }

    @Test
    void retriesTransientFailureThenSucceeds() throws Exception {
        DOWNSTREAM.stubFor(post(urlEqualTo(SUBMIT_PATH))
                .inScenario("flaky-partner")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(503))
                .willSetStateTo("recovered"));
        DOWNSTREAM.stubFor(post(urlEqualTo(SUBMIT_PATH))
                .inScenario("flaky-partner")
                .whenScenarioStateIs("recovered")
                .willReturn(aResponse()
                        .withStatus(202)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"reference":"PARTNER-ACK-2","status":"ACCEPTED"}
                                """)));

        submit("key-retry", "SHP-1002")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.downstreamReference").value("PARTNER-ACK-2"));

        DOWNSTREAM.verify(2, postRequestedFor(urlEqualTo(SUBMIT_PATH)));
    }

    @Test
    void rejectsKeyReuseWithDifferentPayload() throws Exception {
        DOWNSTREAM.stubFor(acceptsSubmission());

        String shipmentId = JsonPath.read(submit("key-reuse", "SHP-2001")
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.shipmentId");

        submit("key-reuse", "SHP-2002")
                .andExpect(status().isUnprocessableEntity());

        DOWNSTREAM.verify(1, postRequestedFor(urlEqualTo(SUBMIT_PATH)));
        mvc.perform(get("/api/shipments/{id}", shipmentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"));
    }
}