package com.nsure.common;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.servers.Server;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Versioned API (NS-SH12-001, spec §10 API-EX): every endpoint is served under {@code /v1/...} as well as at its
 * unversioned path, so {@code /v1/portfolio/policies} is {@code /portfolio/policies}. Clients (the workspace, the
 * portals and integrators) call {@code /v1}; the unversioned paths stay for existing clients and answer the same.
 *
 * <p>The version is taken off the path before anything else sees the request (security rules, idempotency, the work
 * ownership guard and the controllers all read the unversioned path), so one access rule covers both forms. A version
 * this build does not serve ({@code /v2/...}) is 404 with the supported versions named. Every response carries
 * {@value #HEADER}. The OpenAPI description lists {@code /v1} as the server to use.
 */
@Configuration
public class ApiVersioning {

    /** The response header naming the API version that answered. */
    public static final String HEADER = "Nsure-Api-Version";
    /** The current (and only) API version. */
    public static final String CURRENT = "1";
    public static final List<String> SUPPORTED = List.of("1");

    private static final Pattern VERSIONED = Pattern.compile("^/v(\\d+)(/.*)?$");

    /** The OpenAPI document's own path (springdoc's /v3 is the OpenAPI version, not an API version). */
    private static final String OPENAPI_DOCS = "/v3/api-docs";

    /** The unversioned path for a request path, or null when the path names no version. */
    static String strip(String path) {
        if (version(path) == null) {
            return null;
        }
        Matcher m = VERSIONED.matcher(path);
        m.matches();
        return m.group(2) == null ? "/" : m.group(2);
    }

    /** The version a path names ("1" for /v1/...), or null. */
    static String version(String path) {
        String p = path == null ? "" : path;
        if (p.equals(OPENAPI_DOCS) || p.startsWith(OPENAPI_DOCS + "/") || p.startsWith(OPENAPI_DOCS + ".")) {
            return null;
        }
        Matcher m = VERSIONED.matcher(p);
        return m.matches() ? m.group(1) : null;
    }

    @Bean
    VersionFilter apiVersionFilter() {
        return new VersionFilter();
    }

    /** OpenAPI: /v1 is the server to call; the unversioned paths are the same API kept for existing clients. */
    @Bean
    OpenApiCustomizer apiVersionOpenApi() {
        return openApi -> describe(openApi);
    }

    static void describe(OpenAPI openApi) {
        Info info = openApi.getInfo() == null ? new Info() : openApi.getInfo();
        info.setTitle("Nsure Life API");
        info.setVersion("v" + CURRENT);
        info.setDescription("Every path below is served under /v" + CURRENT + " (for example /v" + CURRENT
                + "/portfolio/policies). Call the versioned path; the unversioned path answers the same and is kept"
                + " for existing clients. Responses carry the header " + HEADER + ". A breaking change is published as"
                + " a new version beside this one, never in place.");
        openApi.setInfo(info);
        openApi.setServers(List.of(
                new Server().url("/v" + CURRENT).description("API version " + CURRENT + " (current; use this)"),
                new Server().url("/").description("Unversioned paths, the same as version " + CURRENT
                        + " (kept for existing clients)")));
        openApi.addExtension("x-api-versions", SUPPORTED);
    }

    /** Takes the version off the path before security, filters and controllers read it. */
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public static class VersionFilter extends OncePerRequestFilter {

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String context = request.getContextPath() == null ? "" : request.getContextPath();
            String uri = request.getRequestURI() == null ? "" : request.getRequestURI();
            String path = uri.substring(Math.min(context.length(), uri.length()));
            String version = version(path);
            response.setHeader(HEADER, CURRENT);
            if (version == null) {
                chain.doFilter(request, response);
                return;
            }
            if (!SUPPORTED.contains(version)) {
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
                response.setContentType("application/json");
                response.getWriter().write("{\"status\":404,\"code\":\"API_VERSION_NOT_SUPPORTED\",\"message\":\"API"
                        + " version v" + version + " is not served; supported: v" + String.join(", v", SUPPORTED)
                        + ".\"}");
                return;
            }
            response.setHeader(HEADER, version);
            chain.doFilter(new Unversioned(request, context, strip(path)), response);
        }
    }

    /** The request as if it had been sent to the unversioned path. */
    static final class Unversioned extends HttpServletRequestWrapper {

        private final String uri;
        private final String servletPath;

        Unversioned(HttpServletRequest request, String context, String path) {
            super(request);
            this.uri = context + path;
            String sp = request.getServletPath();
            this.servletPath = sp != null && version(sp) != null ? strip(sp) : sp;
        }

        @Override
        public String getRequestURI() {
            return uri;
        }

        @Override
        public StringBuffer getRequestURL() {
            StringBuffer original = super.getRequestURL();
            String full = original == null ? uri : original.toString();
            String originalUri = super.getRequestURI();
            int at = originalUri == null ? -1 : full.lastIndexOf(originalUri);
            return new StringBuffer(at < 0 ? full : full.substring(0, at) + uri);
        }

        @Override
        public String getServletPath() {
            return servletPath;
        }
    }
}
