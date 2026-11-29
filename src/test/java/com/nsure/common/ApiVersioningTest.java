package com.nsure.common;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** NS-SH12-001: /v1 is taken off the path; the OpenAPI document's own /v3 path is not an API version. */
class ApiVersioningTest {

    @Test
    void versionedPathsMapToTheUnversionedOnes() {
        assertThat(ApiVersioning.strip("/v1/portfolio/policies")).isEqualTo("/portfolio/policies");
        assertThat(ApiVersioning.strip("/v1")).isEqualTo("/");
        assertThat(ApiVersioning.version("/v2/me")).isEqualTo("2");
        assertThat(ApiVersioning.version("/portfolio/policies")).isNull();
        assertThat(ApiVersioning.version("/v3/api-docs")).isNull();
        assertThat(ApiVersioning.version("/v3/api-docs/swagger-config")).isNull();
        assertThat(ApiVersioning.strip("/v1/v3/api-docs")).isEqualTo("/v3/api-docs");
    }
}
