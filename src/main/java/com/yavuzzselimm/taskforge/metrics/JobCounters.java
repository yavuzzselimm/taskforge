package com.yavuzzselimm.taskforge.metrics;

import com.yavuzzselimm.taskforge.handler.JobHandlerRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * İş sayaçlarını açılışta 0 ile kaydeder. Micrometer sayacı ilk artışta oluşturur; seri Prometheus'ta
 * doğrudan 3 gibi bir değerle belirirse increase() o ilk artışı göremez ve nadir olaylar grafikte kaybolur.
 */
@Component
public class JobCounters implements MeterBinder {

    private static final List<String> NAMES = List.of(
            "jobs.submitted", "jobs.completed", "jobs.failed",
            "job.retries", "expired.leases", "stale.result.writes");

    private final JobHandlerRegistry handlerRegistry;

    public JobCounters(JobHandlerRegistry handlerRegistry) {
        this.handlerRegistry = handlerRegistry;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        for (String jobType : handlerRegistry.supportedTypes()) {
            for (String name : NAMES) {
                Counter.builder(name).tag("job_type", jobType).register(registry);
            }
        }
    }
}
