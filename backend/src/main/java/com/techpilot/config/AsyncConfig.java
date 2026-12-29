package com.techpilot.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 独立异步线程池配置：
 * 将慢 IO 的大模型 SSE 流式推理与工具执行，从 Tomcat Web 工作线程池中彻底隔离，
 * 防止大模型长连接耗尽 Servlet 容器线程，拖垮健康检查与普通业务接口。
 */
@Configuration
public class AsyncConfig {

    @Bean(name = "llmExecutor")
    public Executor llmExecutor(TechPilotProperties properties) {
        TechPilotProperties.Executor cfg = properties.executor();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(cfg.llmCorePoolSize());
        executor.setMaxPoolSize(cfg.llmMaxPoolSize());
        executor.setQueueCapacity(cfg.llmQueueCapacity());
        executor.setThreadNamePrefix("tp-llm-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(15);
        executor.initialize();
        return executor;
    }

    @Bean(name = "toolExecutor")
    public Executor toolExecutor(TechPilotProperties properties) {
        TechPilotProperties.Executor cfg = properties.executor();
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(cfg.toolCorePoolSize());
        executor.setMaxPoolSize(cfg.toolMaxPoolSize());
        executor.setQueueCapacity(64);
        executor.setThreadNamePrefix("tp-tool-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        executor.initialize();
        return executor;
    }
}
