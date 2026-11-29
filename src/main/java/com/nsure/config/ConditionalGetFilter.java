package com.nsure.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.InputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.ShallowEtagHeaderFilter;

/**
 * Conditional GET for JSON reads: every successful GET answer in JSON carries a strong {@code ETag} (a hash of the
 * body), and a request whose {@code If-None-Match} still matches is answered {@code 304 Not Modified} without the
 * body, so a client that kept the last answer (the workspace's request cache does, in memory) re-reads a long list
 * for a few bytes.
 *
 * <p>Answers keep Spring Security's {@code Cache-Control: no-store}: a browser never writes authenticated data to its
 * disk cache, and the ETag is used only by a client that holds the body itself. The stock filter skips no-store
 * answers, so this one decides eligibility on the method, status and content type alone. Errors (4xx/5xx), writes
 * and non-JSON answers (files, PDFs, CSV) pass unchanged. It runs ahead of Spring Security, so it sees the final
 * status and headers. {@code nsure.http.etag=false} switches it off.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class ConditionalGetFilter extends ShallowEtagHeaderFilter {

    private final boolean enabled;

    public ConditionalGetFilter(@Value("${nsure.http.etag:true}") boolean enabled) {
        this.enabled = enabled;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !enabled || !(HttpMethod.GET.matches(request.getMethod()) || HttpMethod.HEAD.matches(request.getMethod()));
    }

    @Override
    protected boolean isEligibleForEtag(HttpServletRequest request, HttpServletResponse response, int status,
            InputStream body) {
        if (response.isCommitted() || status < 200 || status >= 300
                || !(HttpMethod.GET.matches(request.getMethod()) || HttpMethod.HEAD.matches(request.getMethod()))) {
            return false;
        }
        String type = response.getContentType();
        return type != null && type.toLowerCase(java.util.Locale.ROOT).contains("json");
    }
}
