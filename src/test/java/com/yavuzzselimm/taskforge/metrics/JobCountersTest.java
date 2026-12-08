package com.yavuzzselimm.taskforge.metrics;

import com.yavuzzselimm.taskforge.TestcontainersConfiguration;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "taskforge.worker.enabled=false")
@Import(TestcontainersConfiguration.class)
class JobCountersTest {

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    void rareEventCounters_existBeforeTheFirstEvent() {
        for (String name : new String[]{"expired.leases", "stale.result.writes", "jobs.failed"}) {
            Counter counter = meterRegistry.find(name).tag("job_type", "SEND_ORDER_EMAIL").counter();
            assertThat(counter).as(name).isNotNull();
        }
    }
}
