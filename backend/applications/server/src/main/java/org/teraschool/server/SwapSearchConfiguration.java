package org.teraschool.server;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/** 短时只读搜索使用有界线程池，集中排课时仍给其他业务请求保留处理能力。 */
@Configuration(proxyBeanMethods = false)
class SwapSearchConfiguration {
  @Bean(defaultCandidate = false)
  ThreadPoolTaskExecutor swapSearchExecutor() {
    var executor = new ThreadPoolTaskExecutor();
    executor.setThreadNamePrefix("swap-search-");
    executor.setCorePoolSize(2);
    executor.setMaxPoolSize(2);
    executor.setQueueCapacity(8);
    return executor;
  }
}
