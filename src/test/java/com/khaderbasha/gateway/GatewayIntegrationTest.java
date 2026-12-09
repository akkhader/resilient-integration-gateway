package com.khaderbasha.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.khaderbasha.gateway.deadletter.DeadLetterRepository;
import com.khaderbasha.gateway.shipment.ShipmentRepository;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.client.WireMock;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
abstract class GatewayIntegrationTest {

    static final WireMockServer DOWNSTREAM;

    static {
        DOWNSTREAM = new WireMockServer(options().dynamicPort());
        DOWNSTREAM.start();
        Runtime.getRuntime().addShutdownHook(new Thread(DOWNSTREAM::stop));
    }

    @DynamicPropertySource
    static void downstreamBaseUrl(DynamicPropertyRegistry registry) {
        registry.add("downstream.base-url", DOWNSTREAM::baseUrl);
    }

    @Autowired
    protected MockMvc mvc;

    @Autowired
    protected CircuitBreakerRegistry circuitBreakers;

    @Autowired
    protected ShipmentRepository shipments;

    @Autowired
    protected DeadLetterRepository deadLetters;

    @BeforeEach
    void resetExternalAndLocalState() {
        DOWNSTREAM.resetAll();
        circuitBreakers.circuitBreaker("downstream").reset();
        deadLetters.deleteAll();
        shipments.deleteAll();
    }

    protected ResultActions submit(String idempotencyKey, String reference) throws Exception {
        return submit(idempotencyKey, reference, null);
    }

    protected ResultActions submit(String idempotencyKey, String reference, String correlationId) throws Exception {
        MockHttpServletRequestBuilder request = post("/api/shipments/submit")
                .header("Idempotency-Key", idempotencyKey)
                .contentType(APPLICATION_JSON)
                .content(body(reference));
        if (correlationId != null) {
            request.header("X-Correlation-Id", correlationId);
        }
        return mvc.perform(request);
    }

    protected ResultActions replay(String shipmentId) throws Exception {
        return mvc.perform(post("/api/shipments/{id}/replay", shipmentId));
    }

    private String body(String reference) {
        return """
                {"reference":"%s","origin":"RUH","destination":"JED","weightKg":12.5}
                """.formatted(reference);
    }

    protected static MappingBuilder acceptsSubmission() {
        return WireMock.post(urlEqualTo("/v1/shipments"))
                .willReturn(aResponse()
                        .withStatus(202)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"reference":"PARTNER-ACK-1","status":"ACCEPTED"}
                                """));
    }

    protected static MappingBuilder returnsServerError() {
        return WireMock.post(urlEqualTo("/v1/shipments"))
                .willReturn(aResponse()
                        .withStatus(503)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {"error":"partner unavailable"}
                                """));
    }
}