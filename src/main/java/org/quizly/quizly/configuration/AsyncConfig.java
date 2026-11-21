package org.quizly.quizly.configuration;

import java.util.concurrent.Executor;
import org.quizly.quizly.core.util.TaskSlotLimiter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
@EnableAsync(proxyTargetClass = true)
public class AsyncConfig {

    @Bean(name = "openAiTaskExecutor")
    public Executor openAiTaskExecutor() {
        return createVirtualThreadExecutor("OpenAi-");
    }
    @Bean
    public TaskSlotLimiter quizSlotLimiter(
        @Value("${async.quiz.concurrency-limit:50}") int maxSlots,
        @Value("${async.quiz.max-waiting-requests:50}") int maxWaitingRequests,
        @Value("${async.quiz.acquire-timeout-millis:1000}") long acquireTimeoutMillis) {
        return new TaskSlotLimiter("Quiz", maxSlots, maxWaitingRequests, acquireTimeoutMillis);
    }

    @Bean
    public TaskSlotLimiter mockExamSlotLimiter(
        @Value("${async.mock-exam.concurrency-limit:30}") int maxSlots,
        @Value("${async.mock-exam.max-waiting-requests:20}") int maxWaitingRequests,
        @Value("${async.mock-exam.acquire-timeout-millis:1000}") long acquireTimeoutMillis) {
        return new TaskSlotLimiter("MockExam", maxSlots, maxWaitingRequests, acquireTimeoutMillis);
    }

    private Executor createVirtualThreadExecutor(String threadNamePrefix) {
        SimpleAsyncTaskExecutor executor = new SimpleAsyncTaskExecutor(threadNamePrefix);
        executor.setVirtualThreads(true);
        return executor;
    }

    @Bean(name = "ocrTaskExecutor")
    public Executor ocrTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(20);
        executor.setMaxPoolSize(40);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("OCR-");
        executor.initialize();
        return executor;
    }

    @Bean(name = "notificationTaskExecutor")
    public Executor notificationTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(5);
        executor.setMaxPoolSize(10);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("Notification-");
        executor.initialize();
        return executor;
    }

}
