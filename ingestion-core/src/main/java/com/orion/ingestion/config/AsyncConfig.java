package com.orion.ingestion.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.EnableAsync;

@Configuration
@EnableAsync
public class AsyncConfig {

    /**
     * Dedicated virtual-thread task executor for asynchronous audit logging
     * and non-blocking background workers.
     */
    @Bean(name = "auditExecutor")
    public TaskExecutor auditExecutor() {
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor("orion-audit-vt-");
        executor.setVirtualThreads(true);
        return executor;
    }
}
