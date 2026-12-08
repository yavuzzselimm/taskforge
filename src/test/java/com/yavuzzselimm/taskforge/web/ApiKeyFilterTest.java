package com.yavuzzselimm.taskforge.web;

import com.yavuzzselimm.taskforge.TestcontainersConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "taskforge.worker.enabled=false")
@Import(TestcontainersConfiguration.class)
class ApiKeyFilterTest {

    private static final String BODY = "{\"type\":\"SEND_ORDER_EMAIL\",\"payload\":{}}";

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private ApiKeyFilter filter;

    @Value("${taskforge.security.api-key}")
    private String apiKey;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filter).build();
    }

    @Test
    void requestWithoutKey_isRejected() throws Exception {
        mockMvc.perform(post("/api/v1/jobs").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType("application/problem+json"))
                .andExpect(jsonPath("$.title").value("Unauthorized"));
    }

    @Test
    void requestWithWrongKey_isRejected() throws Exception {
        mockMvc.perform(get("/api/v1/jobs").header(ApiKeyFilter.HEADER, apiKey + "x"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void requestWithKey_isAccepted() throws Exception {
        mockMvc.perform(post("/api/v1/jobs").header(ApiKeyFilter.HEADER, apiKey)
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isAccepted());
    }

    @Test
    void healthIsOpen_butOtherActuatorEndpointsNeedTheKey() throws Exception {
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/metrics").header(ApiKeyFilter.HEADER, apiKey)).andExpect(status().isOk());
    }

    @Test
    void missingOrShortKey_failsAtStartup() {
        assertThatThrownBy(() -> new ApiKeyFilter("")).hasMessageContaining("TASKFORGE_SECURITY_API_KEY");
        assertThatThrownBy(() -> new ApiKeyFilter("short")).hasMessageContaining("at least 16");
    }
}
