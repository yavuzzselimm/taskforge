package com.yavuzzselimm.management;

import com.yavuzzselimm.taskforge.web.ApiKeyFilter;
import org.springframework.boot.actuate.autoconfigure.web.ManagementContextConfiguration;
import org.springframework.boot.actuate.autoconfigure.web.ManagementContextType;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;

/**
 * Yönetim portu ayrıysa (worker profili) actuator ayrı bir child context'te çalışır ve ana
 * context'in filtreleri oraya eklenmez. Aynı API key filtresini oraya da kaydediyoruz.
 *
 * Bilerek com.yavuzzselimm.taskforge dışında: component scan bunu ana context'e yüklememeli.
 * META-INF/spring/...ManagementContextConfiguration.imports üzerinden yüklenir.
 */
@ManagementContextConfiguration(value = ManagementContextType.CHILD, proxyBeanMethods = false)
public class ManagementApiKeyConfiguration {

    @Bean
    FilterRegistrationBean<ApiKeyFilter> managementApiKeyFilter(ApiKeyFilter filter) {
        return new FilterRegistrationBean<>(filter);
    }
}
