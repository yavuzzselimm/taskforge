package com.yavuzzselimm.taskforge.metrics;

import com.yavuzzselimm.taskforge.TestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// Spring Boot testlerde metrik dışa aktarımını kapatıyor; Prometheus ucunu görmek için açıyoruz.
@AutoConfigureMetrics
@SpringBootTest(properties = "taskforge.worker.enabled=false")
@Import(TestcontainersConfiguration.class)
class PrometheusEndpointTest {

    @Autowired
    private WebApplicationContext context;

    @Test
    void exposesJobMetricsInPrometheusFormat() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
        mockMvc.perform(post("/api/v1/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"type\":\"SEND_ORDER_EMAIL\",\"payload\":{}}"))
                .andExpect(status().isAccepted());

        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("jobs_submitted_total{job_type=\"SEND_ORDER_EMAIL\"}")))
                .andExpect(content().string(containsString("queue_depth{")));
    }
}
