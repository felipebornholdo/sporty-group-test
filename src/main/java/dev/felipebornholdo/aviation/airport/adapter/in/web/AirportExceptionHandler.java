package dev.felipebornholdo.aviation.airport.adapter.in.web;

import dev.felipebornholdo.aviation.airport.application.exception.AirportNotFoundException;
import dev.felipebornholdo.aviation.airport.application.exception.DeadlineExceededException;
import dev.felipebornholdo.aviation.airport.application.exception.ProviderFailure;
import dev.felipebornholdo.aviation.airport.domain.InvalidIcaoCodeException;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import static dev.felipebornholdo.aviation.airport.adapter.in.web.AirportProblem.*;

@RestControllerAdvice(assignableTypes = AirportController.class)
public class AirportExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(AirportExceptionHandler.class);

    @ExceptionHandler(Exception.class)
    ProblemDetail handle(Exception exception, HttpServletRequest request) throws Exception {
        var kind = switch (exception) {
            case InvalidIcaoCodeException _ -> INVALID_ICAO_CODE;
            case AirportNotFoundException _ -> AIRPORT_NOT_FOUND;
            case DeadlineExceededException _, ProviderFailure _ -> SERVICE_TEMPORARILY_UNAVAILABLE;
            case ErrorResponse _ -> throw exception;
            default -> INTERNAL_SERVER_ERROR;
        };
        if (kind.status.is5xxServerError()) {
            var event = kind == INTERNAL_SERVER_ERROR ? log.atError() : log.atWarn();
            String outcome = exception instanceof ProviderFailure failure
                    ? failure.kind().name() : exception.getClass().getSimpleName();
            event.addKeyValue("status", kind.status.value()).addKeyValue("code", kind.name())
                    .addKeyValue("outcome", outcome).log("Airport request failed");
        }
        var problem = ProblemDetail.forStatusAndDetail(kind.status, kind.detail);
        String type = kind == SERVICE_TEMPORARILY_UNAVAILABLE
                ? "service-unavailable" : kind.name().toLowerCase(Locale.ROOT).replace('_', '-');
        problem.setType(URI.create("urn:problem:" + type));
        problem.setTitle(kind.title);
        problem.setProperty("code", kind.name());
        problem.setInstance(URI.create(request.getRequestURI()));
        return problem;
    }
}
