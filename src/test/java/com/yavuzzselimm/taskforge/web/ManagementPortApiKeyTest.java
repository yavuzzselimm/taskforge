package com.yavuzzselimm.taskforge.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.context.annotation.Import;

import com.yavuzzselimm.taskforge.TestcontainersConfiguration;

// Worker'larda actuator ayrı portta (child context) çalışıyor; filtre oraya da uygulanmalı.
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "taskforge.worker.enabled=false",
                "management.server.port=0"
        })
@Import(TestcontainersConfiguration.class)
class ManagementPortApiKeyTest {

    private static final String KEY = "test-api-key-0123456789";

    @LocalManagementPort
    int managementPort;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void managementPort_requiresKeyExceptForHealth() throws Exception {
        assertThat(get("/actuator/health", null)).isEqualTo(200);
        assertThat(get("/actuator/metrics", null)).isEqualTo(401);
        assertThat(get("/actuator/metrics", "wrong-key-0123456789")).isEqualTo(401);
        assertThat(get("/actuator/metrics", KEY)).isEqualTo(200);
    }

    private int get(String path, String key) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path));
        if (key != null) {
            builder.header(ApiKeyFilter.HEADER, key);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
