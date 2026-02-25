package io.github.kuebyte.base.redis;

import io.github.kuebyte.base.core.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;

import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 验证声明式 {@link DistributedLock} 注解与 {@link DistributedLockAspect} AOP 切面的
 * SpEL 键解析、Watchdog/Lease 模式、失败策略（抛异常/静默跳过）及线程安全释放。
 */
class DistributedLockAspectTest {

    private AnnotationConfigApplicationContext context;
    private RedissonClient redissonClient;
    private SampleLockedService lockedService;

    @Configuration
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    static class TestAopConfig {

        @Bean
        RedissonClient redissonClient() {
            return mock(RedissonClient.class);
        }

        @Bean
        DistributedLockHelper distributedLockHelper(RedissonClient redissonClient) {
            return new DistributedLockHelper(redissonClient);
        }

        @Bean
        DistributedLockAspect distributedLockAspect(DistributedLockHelper helper) {
            return new DistributedLockAspect(helper);
        }

        @Bean
        SampleLockedService sampleLockedService() {
            return new SampleLockedService();
        }
    }

    static class SampleLockedService {

        private final AtomicInteger invocations = new AtomicInteger();

        public int invocationCount() {
            return invocations.get();
        }

        @DistributedLock(key = "'score:batch:' + #cutoff", waitTime = 0, leaseTime = -1)
        public String runSpelWatchdog(String cutoff) {
            invocations.incrementAndGet();
            return "done-" + cutoff;
        }

        @DistributedLock(
                prefix = "cache:rebuild:",
                key = "#scene",
                waitTime = 2,
                leaseTime = 15,
                timeUnit = TimeUnit.SECONDS,
                failMessage = "当前场景正在重建"
        )
        public String runPrefixLease(String scene) {
            invocations.incrementAndGet();
            return "rebuilt-" + scene;
        }

        @DistributedLock(key = "outbox:fallback:lock", failStrategy = DistributedLock.FailStrategy.SKIP)
        public void runStaticKeySkipVoid() {
            invocations.incrementAndGet();
        }

        @DistributedLock(key = "job:#{#jobId}", failStrategy = DistributedLock.FailStrategy.SKIP)
        public boolean runTemplateSkipBoolean(long jobId) {
            invocations.incrementAndGet();
            return true;
        }

        @DistributedLock(key = "'int-job:' + #id", failStrategy = DistributedLock.FailStrategy.SKIP)
        public int runSkipInt(int id) {
            invocations.incrementAndGet();
            return 99;
        }

        @DistributedLock(key = "'opt-job:' + #id", failStrategy = DistributedLock.FailStrategy.SKIP)
        public Optional<String> runSkipOptional(String id) {
            invocations.incrementAndGet();
            return Optional.of("ok-" + id);
        }

        @DistributedLock(key = "'err-job:' + #id")
        public void runThrowsException(String id) {
            invocations.incrementAndGet();
            throw new IllegalStateException("模拟业务异常");
        }
    }

    @BeforeEach
    void setUp() {
        context = new AnnotationConfigApplicationContext(TestAopConfig.class);
        redissonClient = context.getBean(RedissonClient.class);
        lockedService = context.getBean(SampleLockedService.class);
    }

    @AfterEach
    void tearDown() {
        context.close();
        Thread.interrupted(); // 清理可能的中断标志，避免影响其他用例
    }

    @Test
    void shouldAcquireSpelWatchdogLockAndUnlockSafely() throws Exception {
        RLock lock = mock(RLock.class);
        when(redissonClient.getLock("score:batch:2026-12-20")).thenReturn(lock);
        when(lock.tryLock(0L, -1L, TimeUnit.SECONDS)).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);

        String result = lockedService.runSpelWatchdog("2026-12-20");

        assertThat(result).isEqualTo("done-2026-12-20");
        assertThat(lockedService.invocationCount()).isEqualTo(1);
        verify(lock).tryLock(0L, -1L, TimeUnit.SECONDS);
        verify(lock).unlock();
    }

    @Test
    void shouldSupportPrefixFixedLeaseAndThrowConflictWhenLockBusy() throws Exception {
        RLock lock = mock(RLock.class);
        when(redissonClient.getLock("cache:rebuild:discover")).thenReturn(lock);
        when(lock.tryLock(2L, 15L, TimeUnit.SECONDS)).thenReturn(false);

        assertThatThrownBy(() -> lockedService.runPrefixLease("discover"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException biz = (BusinessException) ex;
                    assertThat(biz.getHttpStatus()).isEqualTo(409);
                    assertThat(biz.getReason()).isEqualTo("distributed_lock_busy");
                    assertThat(biz.getMessage()).isEqualTo("当前场景正在重建");
                });

        assertThat(lockedService.invocationCount()).isZero();
        verify(lock, never()).unlock();
    }

    @Test
    void shouldSkipSilentlyWithSafeDefaultReturnValuesWhenLockBusy() throws Exception {
        RLock staticLock = mock(RLock.class);
        when(redissonClient.getLock("outbox:fallback:lock")).thenReturn(staticLock);
        when(staticLock.tryLock(0L, -1L, TimeUnit.SECONDS)).thenReturn(false);

        RLock templateLock = mock(RLock.class);
        when(redissonClient.getLock("job:42")).thenReturn(templateLock);
        when(templateLock.tryLock(0L, -1L, TimeUnit.SECONDS)).thenReturn(false);

        RLock intLock = mock(RLock.class);
        when(redissonClient.getLock("int-job:7")).thenReturn(intLock);
        when(intLock.tryLock(0L, -1L, TimeUnit.SECONDS)).thenReturn(false);

        RLock optLock = mock(RLock.class);
        when(redissonClient.getLock("opt-job:abc")).thenReturn(optLock);
        when(optLock.tryLock(0L, -1L, TimeUnit.SECONDS)).thenReturn(false);

        lockedService.runStaticKeySkipVoid();
        assertThat(lockedService.runTemplateSkipBoolean(42L)).isFalse();
        assertThat(lockedService.runSkipInt(7)).isZero();
        assertThat(lockedService.runSkipOptional("abc")).isEmpty();
        assertThat(lockedService.invocationCount()).isZero();
    }

    @Test
    void shouldUnlockSafelyOnBusinessExceptionAndAvoidUnlockWhenNotHeld() throws Exception {
        RLock heldLock = mock(RLock.class);
        when(redissonClient.getLock("err-job:1")).thenReturn(heldLock);
        when(heldLock.tryLock(0L, -1L, TimeUnit.SECONDS)).thenReturn(true);
        when(heldLock.isHeldByCurrentThread()).thenReturn(true);

        assertThatThrownBy(() -> lockedService.runThrowsException("1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("模拟业务异常");
        verify(heldLock).unlock();

        // 若执行期间锁已过期不再由当前线程持有，则不得误调 unlock()
        RLock expiredLock = mock(RLock.class);
        when(redissonClient.getLock("err-job:2")).thenReturn(expiredLock);
        when(expiredLock.tryLock(0L, -1L, TimeUnit.SECONDS)).thenReturn(true);
        when(expiredLock.isHeldByCurrentThread()).thenReturn(false);

        assertThatThrownBy(() -> lockedService.runThrowsException("2"))
                .isInstanceOf(IllegalStateException.class);
        verify(expiredLock, never()).unlock();
    }

    @Test
    void shouldRestoreInterruptFlagWhenInterruptedWhileAcquiringLock() throws Exception {
        RLock lock = mock(RLock.class);
        when(redissonClient.getLock("outbox:fallback:lock")).thenReturn(lock);
        when(lock.tryLock(0L, -1L, TimeUnit.SECONDS)).thenThrow(new InterruptedException("interrupted"));

        lockedService.runStaticKeySkipVoid();

        assertThat(Thread.currentThread().isInterrupted()).isTrue();
        assertThat(lockedService.invocationCount()).isZero();
    }
}
