package dev.felipebornholdo.aviation.airport.adapter.in.web;

import dev.felipebornholdo.aviation.airport.application.Deadline;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.application.port.out.AirportProvider;
import dev.felipebornholdo.aviation.airport.application.usecase.FindAirportByIcaoUseCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AirportControllerTest {
    private ResultActions lookup(AirportProvider provider, Duration budget) throws Exception {
        var controller = new AirportController(new FindAirportByIcaoUseCase(provider));
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new AirportExceptionHandler()).build();
        return mvc.perform(get("/api/v1/airports/KJFK")
                        .requestAttr(AirportRequestFilter.DEADLINE, Deadline.after(budget)))
                .andExpect(request().asyncNotStarted());
    }

    @Test
    void expiredDeadlineReturnsUnavailable() throws Exception {
        lookup((code, deadline) -> { throw new AssertionError("Unexpected lookup"); }, Duration.ZERO)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SERVICE_TEMPORARILY_UNAVAILABLE"));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unexpectedArgumentErrorIsNotAnInvalidIcaoCode(CapturedOutput output) throws Exception {
        var response = lookup((code, deadline) -> {
            throw new IllegalArgumentException("internal-marker");
        }, Duration.ofSeconds(2))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andReturn().getResponse();
        assertThat(response.getContentAsString()).doesNotContain("internal-marker");
        assertThat(output.getAll()).contains("Airport request failed").doesNotContain("internal-marker");
    }

    @Test
    void filterClearsBothIdsEvenWhenTheRequestFailsAfterJoiningALookup() {
        var response = new MockHttpServletResponse();
        var filter = new AirportRequestFilter();
        assertThatThrownBy(() -> filter.doFilter(new MockHttpServletRequest(), response,
                (request, result) -> {
                    String id = response.getHeader("X-Correlation-ID");
                    assertThat(id).isNotBlank();
                    assertThat(MDC.get("correlationId")).isEqualTo(id);
                    assertThat(MDC.get("lookupId")).isEqualTo(id);
                    MDC.put("lookupId", "initiator");
                    throw new IllegalStateException();
                })).isInstanceOf(IllegalStateException.class);
        assertThat(MDC.get("correlationId")).isNull();
        assertThat(MDC.get("lookupId")).isNull();
    }

    @Test
    void providerTimeoutUsesSameProblemContract() throws Exception {
        lookup((code, deadline) -> {
            throw new ProviderFailure(ProviderFailure.Kind.TIMEOUT);
        }, Duration.ofSeconds(2))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.type").value("urn:problem:service-unavailable"))
                .andExpect(jsonPath("$.code").value("SERVICE_TEMPORARILY_UNAVAILABLE"));
    }
}
