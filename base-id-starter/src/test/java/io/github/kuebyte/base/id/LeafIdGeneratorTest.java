package io.github.kuebyte.base.id;

import io.github.kuebyte.base.id.autoconfigure.BaseIdAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * 分布式发号器全链路单元测试：
 * 覆盖 60 位 Feistel 双射与正交性、真实 H2 数据库 PROPAGATION_REQUIRES_NEW 事务隔离、
 * 61+1 位标准 Snowflake 虚拟线程并发与时钟回拨保护、动态步长自适应扩缩容、
 * 降级与在途预取即时自愈，以及自动装配与生命周期治理。
 */
class LeafIdGeneratorTest {

    private static final String TEST_SECRET =
            "unit-test-feistel-master-secret-2026-change-in-production-64bytes";

    private static DataSource createH2SegmentDataSource() {
        String dbName = "id_test_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1",
                "sa",
                ""
        );
        ds.setDriverClassName("org.h2.Driver");
        new JdbcTemplate(ds).execute("""
                CREATE TABLE id_segments (
                    biz_tag     VARCHAR(128) PRIMARY KEY,
                    max_id      BIGINT       NOT NULL DEFAULT 0,
                    step        BIGINT       NOT NULL DEFAULT 1000,
                    description VARCHAR(256) NOT NULL DEFAULT '',
                    created_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at  TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        return ds;
    }

    @Test
    void feistel16BitShouldBeExhaustiveBijection() {
        FeistelCipher cipher = FeistelCipher.create("exhaustive-bijection-key-2026", "exhaustive_tag", 16);
        int maxVal = (int) cipher.getMaxId();
        boolean[] seen = new boolean[maxVal + 1];

        for (int id = 1; id <= maxVal; id++) {
            long obf = cipher.obfuscate(id);
            assertThat(obf).isGreaterThan(0L).isLessThanOrEqualTo(maxVal);
            assertThat(seen[(int) obf]).as("检测到碰撞 obf=%d", obf).isFalse();
            seen[(int) obf] = true;
            assertThat(cipher.deobfuscate(obf)).isEqualTo(id);
        }
        for (int obf = 1; obf <= maxVal; obf++) {
            assertThat(seen[obf]).as("缺少满射输出 %d", obf).isTrue();
        }
    }

    @Test
    void feistel60BitShouldBeDeterministicBijectionAndOrthogonalToDegradedSpace() {
        FeistelCipher cipherA = FeistelCipher.create(TEST_SECRET, "post_id");
        FeistelCipher cipherB = FeistelCipher.create(TEST_SECRET, "post_id");
        FeistelCipher otherTag = FeistelCipher.create(TEST_SECRET, "order_id");

        assertThat(cipherA.getBits()).isEqualTo(60);
        assertThat(cipherA.getMaxId()).isEqualTo((1L << 60) - 1L);
        cipherA.verifyRoundTrip();

        Set<Long> seen = new HashSet<>(10_000);
        for (long rawId = 1L; rawId <= 10_000L; rawId++) {
            long obf = cipherA.obfuscate(rawId);
            assertThat(obf).isEqualTo(cipherB.obfuscate(rawId));
            assertThat(obf).isGreaterThan(0L).isLessThan(SnowflakeFallbackGenerator.DEGRADED_ID_MARKER);
            assertThat(SnowflakeFallbackGenerator.isDegradedId(obf)).isFalse();
            assertThat(seen.add(obf)).isTrue();
            assertThat(cipherA.deobfuscate(obf)).isEqualTo(rawId);
        }
        // 不同业务标签派生独立轮密钥，同输入产出不同密文
        assertThat(cipherA.obfuscate(100L)).isNotEqualTo(otherTag.obfuscate(100L));

        assertThatThrownBy(() -> FeistelCipher.create(" ", "post_id"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FeistelCipher.create(TEST_SECRET, "post_id", 61))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FeistelCipher.create(TEST_SECRET, "post_id", 62))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipherA.obfuscate(0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> cipherA.obfuscate(cipherA.getMaxId() + 1L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void jdbcSegmentStoreOnRealH2ShouldIsolateRequiresNewTransactionsAndSupportDynamicStep() {
        DataSource dataSource = createH2SegmentDataSource();
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(dataSource);
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        JdbcSegmentStore store = new JdbcSegmentStore(
                jdbcTemplate, txManager, JdbcSegmentStore.DEFAULT_TABLE_NAME, true, 1000L, JdbcSegmentStore.Dialect.AUTO);

        assertThat(store.getResolvedDialect()).isEqualTo(JdbcSegmentStore.Dialect.STANDARD);
        assertThat(store.getRequiresNewTransactionTemplate()).isNotNull();
        assertThat(store.getRequiresNewTransactionTemplate().getPropagationBehavior())
                .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        TransactionTemplate outerTx = new TransactionTemplate(txManager);
        outerTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);

        // 1. 外层事务内自动初始化并推进号段，随后外层回滚，验证 REQUIRES_NEW 独立提交不回退 max_id
        assertThatThrownBy(() -> outerTx.executeWithoutResult(status -> {
            IdSegment allocated = store.allocateSegment("order_id", 1000L, "订单主键");
            assertThat(allocated.maxId()).isEqualTo(1000L);
            assertThat(allocated.step()).isEqualTo(1000L);
            throw new IllegalStateException("模拟外层业务异常回滚");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(store.getSegment("order_id").maxId()).isEqualTo(1000L);

        // 2. 下次按动态步长 4000 推进，区间精准落在 (1000, 5000]
        IdSegment expanded = store.allocateSegment("order_id", 4000L, "订单主键");
        assertThat(expanded.maxId()).isEqualTo(5000L);
        assertThat(expanded.step()).isEqualTo(4000L);
        assertThat(store.getSegment("order_id").maxId()).isEqualTo(5000L);

        // 3. 表内异常 step <= 1 时内层回滚，不应污染外层事务状态
        jdbcTemplate.update("INSERT INTO id_segments (biz_tag, max_id, step, description) VALUES ('broken_tag', 0, 1, 'bad')");
        outerTx.executeWithoutResult(status -> {
            assertThatThrownBy(() -> store.allocateSegment("broken_tag", 1000L, "bad"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("step 必须大于 1");
            assertThat(status.isRollbackOnly()).isFalse();
        });
    }

    @Test
    void jdbcSegmentStoreOnRealH2ShouldBeAtomicUnderConcurrentAllocations() throws Exception {
        DataSource dataSource = createH2SegmentDataSource();
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(dataSource);
        JdbcSegmentStore store = new JdbcSegmentStore(
                new JdbcTemplate(dataSource), txManager, JdbcSegmentStore.DEFAULT_TABLE_NAME, true, 100L);

        int threads = 8;
        int roundsPerThread = 10;
        Set<Long> allocatedMaxIds = ConcurrentHashMap.newKeySet();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                tasks.add(() -> {
                    for (int r = 0; r < roundsPerThread; r++) {
                        IdSegment seg = store.allocateSegment("concurrent_tag", 100L, "并发测试");
                        assertThat(allocatedMaxIds.add(seg.maxId())).isTrue();
                    }
                    return null;
                });
            }
            for (Future<Void> f : pool.invokeAll(tasks)) {
                f.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(allocatedMaxIds).hasSize(threads * roundsPerThread);
        assertThat(store.getSegment("concurrent_tag").maxId()).isEqualTo((long) threads * roundsPerThread * 100L);
    }

    @Test
    void snowflakeFallbackShouldUse61BitPayloadWith1024WorkersAnd1024SeqPerMs() throws Exception {
        assertThatThrownBy(() -> new SnowflakeFallbackGenerator(-1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SnowflakeFallbackGenerator(1024))
                .isInstanceOf(IllegalArgumentException.class);

        long baseTime = SnowflakeFallbackGenerator.DEFAULT_EPOCH + 10_000L;
        AtomicLong fakeClock = new AtomicLong(baseTime);
        SnowflakeFallbackGenerator fallback = new SnowflakeFallbackGenerator(1023L, SnowflakeFallbackGenerator.DEFAULT_EPOCH, fakeClock::get);

        assertThat(fallback.getWorkerId()).isEqualTo(1023L);

        // 同毫秒支持完整 1024 个唯一序列号（0..1023）
        Set<Long> sameMsIds = new HashSet<>(1024);
        for (int i = 0; i < 1024; i++) {
            long id = fallback.generateDegraded();
            assertThat(SnowflakeFallbackGenerator.isDegradedId(id)).isTrue();
            assertThat(id).isGreaterThan(SnowflakeFallbackGenerator.DEGRADED_ID_MARKER);
            assertThat(SnowflakeFallbackGenerator.isDegradedId(SnowflakeFallbackGenerator.stripDegradedMarker(id))).isFalse();
            assertThat(sameMsIds.add(id)).isTrue();
        }

        // 第 1025 个同毫秒请求在锁外等待时钟推进，以及短暂时钟回拨自动追平
        ExecutorService single = Executors.newSingleThreadExecutor();
        try {
            Future<Long> waitingNext = single.submit((Callable<Long>) fallback::generateDegraded);
            Thread.sleep(15L);
            assertThat(waitingNext.isDone()).isFalse();

            fakeClock.set(baseTime + 1L);
            assertThat(sameMsIds.add(waitingNext.get(2, TimeUnit.SECONDS))).isTrue();

            fakeClock.set(baseTime);
            Future<Long> backwardRecovered = single.submit((Callable<Long>) fallback::generateDegraded);
            Thread.sleep(15L);
            assertThat(backwardRecovered.isDone()).isFalse();

            fakeClock.set(baseTime + 2L);
            assertThat(sameMsIds.add(backwardRecovered.get(2, TimeUnit.SECONDS))).isTrue();
        } finally {
            single.shutdownNow();
        }
    }

    @Test
    void snowflakeFallbackShouldSupportHighConcurrencyVirtualThreadsWithoutDuplicates() throws Exception {
        SnowflakeFallbackGenerator fallback = new SnowflakeFallbackGenerator(512);
        int threadCount = 32;
        int idsPerThread = 512;
        Set<Long> allIds = ConcurrentHashMap.newKeySet(threadCount * idsPerThread);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> virtualThreads = new ArrayList<>(threadCount);
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

        for (int t = 0; t < threadCount; t++) {
            Thread vt = Thread.ofVirtual().name("vt-snowflake-" + t).start(() -> {
                ready.countDown();
                try {
                    start.await();
                    for (int i = 0; i < idsPerThread; i++) {
                        long id = fallback.generateDegraded();
                        assertThat(SnowflakeFallbackGenerator.isDegradedId(id)).isTrue();
                        allIds.add(id);
                    }
                } catch (Throwable ex) {
                    errors.add(ex);
                }
            });
            virtualThreads.add(vt);
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        for (Thread vt : virtualThreads) {
            vt.join(10_000L);
            assertThat(vt.isAlive()).isFalse();
        }

        assertThat(errors).isEmpty();
        assertThat(allIds).hasSize(threadCount * idsPerThread);
        assertThat(fallback.getDegradedCount()).isEqualTo((long) threadCount * idsPerThread);
    }

    @Test
    void leafGeneratorShouldDynamicallyExpandAndShrinkStepBasedOnConsumptionSpeed() {
        AtomicLong maxId = new AtomicLong(0L);
        List<Long> requestedSteps = Collections.synchronizedList(new ArrayList<>());
        AtomicLong fakeNanos = new AtomicLong(TimeUnit.SECONDS.toNanos(100));

        SegmentStore store = new SegmentStore() {
            @Override
            public IdSegment allocateSegment(String bizTag, long requestedStep, String description) {
                requestedSteps.add(requestedStep);
                long nextMax = maxId.addAndGet(requestedStep);
                return new IdSegment(bizTag, nextMax, requestedStep, description, Instant.now(), Instant.now());
            }

            @Override
            public IdSegment getSegment(String bizTag) {
                return new IdSegment(bizTag, maxId.get(), 10L, "", Instant.now(), Instant.now());
            }
        };

        LeafSegmentGenerator.Options opts = new LeafSegmentGenerator.Options(
                10L, "dynamic-test", 0.2d, 500L, 100L, 1, 0L, 0L,
                null, true, 10L, 40L,
                1_000L, // < 1s 翻倍扩容
                5_000L, // > 5s 减半缩容
                new SnowflakeFallbackGenerator(1)
        );

        try (LeafSegmentGenerator gen = new LeafSegmentGenerator("dyn_tag", store, opts, Runnable::run, null, fakeNanos::get)) {
            // 初始步长 10，快速在 100ms 内消耗触发预取 -> 翻倍扩容至 20
            fakeNanos.addAndGet(TimeUnit.MILLISECONDS.toNanos(100));
            for (int i = 0; i < 12; i++) {
                long id = gen.nextId();
                assertThat(id).isEqualTo(i + 1L);
            }
            assertThat(requestedSteps).containsExactly(10L, 20L);
            assertThat(gen.stats().currentStep()).isEqualTo(20L);

            // 模拟慢速消耗（经过 10s > shrinkThreshold 5s）触发下一段预取 -> 减半缩容回 10
            fakeNanos.addAndGet(TimeUnit.SECONDS.toNanos(10));
            for (int i = 0; i < 10; i++) {
                gen.nextId();
            }
            assertThat(requestedSteps).containsExactly(10L, 20L, 10L);
            assertThat(gen.stats().currentStep()).isEqualTo(10L);
        }
    }

    @Test
    void leafGeneratorShouldDegradeAndRecoverAutomaticallyAndHealOnInFlightPreload() {
        AtomicBoolean dbHealthy = new AtomicBoolean(true);
        AtomicLong maxId = new AtomicLong(0L);
        final long step = 20L;

        SegmentStore mockStore = new SegmentStore() {
            @Override
            public IdSegment allocateSegment(String bizTag, long requestedStep, String description) {
                if (!dbHealthy.get()) {
                    throw new RuntimeException("模拟数据库连接中断");
                }
                long actualStep = requestedStep > 1L ? requestedStep : step;
                long nextMax = maxId.addAndGet(actualStep);
                return new IdSegment(bizTag, nextMax, actualStep, description, Instant.now(), Instant.now());
            }

            @Override
            public IdSegment getSegment(String bizTag) {
                return new IdSegment(bizTag, maxId.get(), step, "", Instant.now(), Instant.now());
            }
        };

        BaseIdProperties props = new BaseIdProperties();
        props.setDefaultStep(step);
        props.setPreloadThreshold(0.2d);
        props.setSwitchWaitTimeoutMs(150L);
        props.setRecoverIntervalMs(50L);
        props.setLoadMaxRetries(1);
        props.getObfuscation().setEnabled(true);
        props.getObfuscation().setSecret(TEST_SECRET);
        props.getDynamicStep().setEnabled(false);

        BaseIdProperties.BizTagConfig itemTag = new BaseIdProperties.BizTagConfig();
        itemTag.setBizTag("item_id");
        itemTag.setStep(step);
        props.setBizTags(List.of(itemTag));

        try (LeafIdGeneratorManager manager = new LeafIdGeneratorManager(mockStore, props)) {
            FeistelCipher expectedCipher = FeistelCipher.create(TEST_SECRET, "item_id");

            // 1. 连续发号跨越 3 个号段，验证双缓冲切换与 Feistel 确定性一致
            Set<Long> normalIds = new HashSet<>();
            for (int i = 1; i <= 55; i++) {
                long id = manager.nextId("item_id");
                assertThat(SnowflakeFallbackGenerator.isDegradedId(id)).isFalse();
                assertThat(id).isEqualTo(expectedCipher.obfuscate(i));
                assertThat(normalIds.add(id)).isTrue();
            }
            assertThat(manager.isDegraded("item_id")).isFalse();
            assertThat(manager.stats().get("item_id").switchCount()).isGreaterThanOrEqualTo(2L);

            // 2. 数据库故障并耗尽当前号段 -> 自动降级至 61+1 位 Snowflake
            dbHealthy.set(false);
            long degradedId = 0L;
            for (int i = 0; i < 60; i++) {
                long id = manager.nextId("item_id");
                if (SnowflakeFallbackGenerator.isDegradedId(id)) {
                    degradedId = id;
                    break;
                }
            }
            assertThat(degradedId).isGreaterThan(SnowflakeFallbackGenerator.DEGRADED_ID_MARKER);
            assertThat(manager.isDegraded("item_id")).isTrue();

            // 3. 数据库恢复 -> 后台探活自动切回 Leaf-Segment 正常模式
            dbHealthy.set(true);
            await().atMost(2, TimeUnit.SECONDS).until(() -> !manager.isDegraded("item_id"));
            long recoveredId = manager.nextId("item_id");
            assertThat(SnowflakeFallbackGenerator.isDegradedId(recoveredId)).isFalse();
        }
    }

    @Test
    void managerShouldShareSchedulerFailFastOnMissingSecretAndWireAutoConfiguration() {
        // 1. 开启混淆但未配密钥时快速失败
        BaseIdProperties missingSecret = new BaseIdProperties();
        missingSecret.getObfuscation().setEnabled(true);
        missingSecret.getObfuscation().setSecret("   ");
        assertThatThrownBy(() -> new LeafIdGeneratorManager(null, missingSecret))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("base.id.obfuscation.secret");

        // 2. 使用真实 H2 数据源验证完整 Spring Boot 自动装配、SmartLifecycle 异步预热与优雅关闭
        DataSource dataSource = createH2SegmentDataSource();
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(BaseIdAutoConfiguration.class))
                .withBean(JdbcTemplate.class, () -> new JdbcTemplate(dataSource))
                .withBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(dataSource))
                .withPropertyValues(
                        "base.id.enabled=true",
                        "base.id.default-step=100",
                        "base.id.obfuscation.enabled=true",
                        "base.id.obfuscation.secret=" + TEST_SECRET,
                        "base.id.obfuscation.bits=60",
                        "base.id.snowflake.worker-id=77",
                        "base.id.biz-tags[0].biz-tag=user_id",
                        "base.id.biz-tags[0].step=100",
                        "base.id.biz-tags[1].biz-tag=post_id",
                        "base.id.biz-tags[1].step=100"
                );

        runner.run(context -> {
            assertThat(context).hasSingleBean(JdbcSegmentStore.class);
            assertThat(context).hasSingleBean(LeafIdGeneratorManager.class);

            LeafIdGeneratorManager manager = context.getBean(LeafIdGeneratorManager.class);
            assertThat(manager.isRunning()).isTrue();
            assertThat(manager.getSnowflakeWorkerId()).isEqualTo(77L);

            await().atMost(2, TimeUnit.SECONDS).untilAsserted(() ->
                    assertThat(manager.stats()).containsKeys("user_id", "post_id"));

            LeafSegmentGenerator userGen = manager.getGeneratorForTest("user_id");
            LeafSegmentGenerator postGen = manager.getGeneratorForTest("post_id");
            assertThat(userGen.getRecoverScheduler()).isSameAs(manager.getSharedRecoverScheduler());
            assertThat(postGen.getRecoverScheduler()).isSameAs(manager.getSharedRecoverScheduler());
            assertThat(userGen.getPreloadExecutor()).isSameAs(postGen.getPreloadExecutor());

            long id = manager.nextId("user_id");
            assertThat(id).isGreaterThan(0L).isLessThan(SnowflakeFallbackGenerator.DEGRADED_ID_MARKER);
            assertThat(SnowflakeFallbackGenerator.isDegradedId(id)).isFalse();

            // 校验优雅关闭
            AtomicBoolean callbackCalled = new AtomicBoolean(false);
            manager.stop(() -> callbackCalled.set(true));
            manager.destroy();
            assertThat(callbackCalled.get()).isTrue();
            assertThat(manager.isRunning()).isFalse();
            assertThatThrownBy(() -> manager.nextId("user_id"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("已关闭");
        });
    }
}
