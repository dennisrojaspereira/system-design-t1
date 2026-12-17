package br.com.technapratica.techshop.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String id = req.getHeader(Correlation.HEADER);
        if (id == null || id.isBlank() || id.length() > 64) id = Correlation.newId();
        MDC.put(Correlation.MDC_KEY, id);
        res.setHeader(Correlation.HEADER, id);
        try {
            chain.doFilter(req, res);
        } finally {
            MDC.remove(Correlation.MDC_KEY);
        }
    }
}
