package dev.felipebornholdo.aviation.airport.adapter.in.web;

import dev.felipebornholdo.aviation.airport.application.Deadline;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class AirportRequestFilter extends OncePerRequestFilter {
    static final String DEADLINE = "airport.deadline";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String id = UUID.randomUUID().toString();
        request.setAttribute(DEADLINE, Deadline.after(Deadline.REQUEST_BUDGET));
        response.setHeader("X-Correlation-ID", id);
        try (var context = MDC.putCloseable("correlationId", id);
             var lookup = MDC.putCloseable("lookupId", id)) {
            filterChain.doFilter(request, response);
        }
    }
}
