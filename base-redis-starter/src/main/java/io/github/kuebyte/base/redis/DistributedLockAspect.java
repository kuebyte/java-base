package io.github.kuebyte.base.redis;

import io.github.kuebyte.base.core.exception.BusinessException;
import io.github.kuebyte.base.core.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.redisson.api.RLock;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.Ordered;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.core.annotation.Order;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.ParserContext;
import org.springframework.expression.spel.standard.SpelExpressionParser;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 声明式 {@link DistributedLock} AOP 切面：
 * <ul>
 *     <li>支持 SpEL 表达式、模板表达式（{@code #{...}}）与纯静态锁名解析；</li>
 *     <li>支持 Watchdog 自动续期（{@code leaseTime <= 0}）与固定 TTL 租约锁；</li>
 *     <li>支持抢锁失败抛 {@link BusinessException} 或静默跳过两种策略；</li>
 *     <li>优先级高于 {@code @Transactional}，确保锁包裹在事务边界之外并在 {@code finally} 中按当前线程持锁状态安全释放。</li>
 * </ul>
 */
@Slf4j
@Aspect
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public class DistributedLockAspect {

    private static final ExpressionParser EXPRESSION_PARSER = new SpelExpressionParser();
    private static final ParameterNameDiscoverer PARAMETER_NAME_DISCOVERER = new DefaultParameterNameDiscoverer();

    private final DistributedLockHelper distributedLockHelper;
    private final ConcurrentHashMap<String, Expression> expressionCache = new ConcurrentHashMap<>();

    public DistributedLockAspect(DistributedLockHelper distributedLockHelper) {
        if (distributedLockHelper == null) {
            throw new IllegalArgumentException("redis: distributedLockHelper 不能为空");
        }
        this.distributedLockHelper = distributedLockHelper;
    }

    @Around("@annotation(distributedLock)")
    public Object around(ProceedingJoinPoint joinPoint, DistributedLock distributedLock) throws Throwable {
        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        Class<?> targetClass = joinPoint.getTarget() != null
                ? AopUtils.getTargetClass(joinPoint.getTarget())
                : signature.getDeclaringType();
        Method specificMethod = AopUtils.getMostSpecificMethod(signature.getMethod(), targetClass);

        String lockKey = resolveLockKey(distributedLock, joinPoint.getTarget(), specificMethod, joinPoint.getArgs());
        RLock lock = distributedLockHelper.getLock(lockKey);

        long waitTime = Math.max(distributedLock.waitTime(), 0L);
        long leaseTime = distributedLock.leaseTime() <= 0L ? -1L : distributedLock.leaseTime();

        boolean locked;
        try {
            locked = lock.tryLock(waitTime, leaseTime, distributedLock.timeUnit());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            locked = false;
            log.warn("等待获取分布式锁时线程被中断: lockKey={}, method={}", lockKey, signature.toShortString());
        }

        if (!locked) {
            if (distributedLock.failStrategy() == DistributedLock.FailStrategy.SKIP) {
                log.info("分布式锁抢占失败，按策略跳过执行: lockKey={}, method={}", lockKey, signature.toShortString());
                return defaultValueForReturnType(signature.getReturnType());
            }
            log.warn("分布式锁抢占失败，拒绝并发执行: lockKey={}, method={}", lockKey, signature.toShortString());
            throw new BusinessException(ErrorCode.CONFLICT, distributedLock.failMessage(), "distributed_lock_busy");
        }

        try {
            return joinPoint.proceed();
        } finally {
            distributedLockHelper.unlockSafely(lock);
        }
    }

    String resolveLockKey(DistributedLock annotation, Object target, Method method, Object[] args) {
        String rawKey = annotation.key();
        if (rawKey == null || rawKey.isBlank()) {
            throw new IllegalArgumentException("redis: @DistributedLock key 不能为空");
        }
        String trimmedKey = rawKey.trim();
        String evaluatedKey;
        if (trimmedKey.contains("#{")) {
            Expression expression = expressionCache.computeIfAbsent(
                    "T:" + trimmedKey,
                    k -> EXPRESSION_PARSER.parseExpression(trimmedKey, ParserContext.TEMPLATE_EXPRESSION)
            );
            evaluatedKey = evaluateExpression(expression, target, method, args);
        } else if (looksLikeSpelExpression(trimmedKey)) {
            Expression expression = expressionCache.computeIfAbsent(
                    "E:" + trimmedKey,
                    k -> EXPRESSION_PARSER.parseExpression(trimmedKey)
            );
            evaluatedKey = evaluateExpression(expression, target, method, args);
        } else {
            evaluatedKey = trimmedKey;
        }

        String prefix = annotation.prefix() != null ? annotation.prefix().trim() : "";
        String fullKey = prefix + (evaluatedKey != null ? evaluatedKey.trim() : "");
        if (fullKey.isBlank()) {
            throw new IllegalArgumentException("redis: @DistributedLock 解析后的锁 key 不能为空，原始表达式: " + rawKey);
        }
        return fullKey;
    }

    private String evaluateExpression(Expression expression, Object target, Method method, Object[] args) {
        MethodBasedEvaluationContext context = new MethodBasedEvaluationContext(
                target, method, args, PARAMETER_NAME_DISCOVERER);
        context.setVariable("methodName", method.getName());
        Object value = expression.getValue(context);
        return value != null ? String.valueOf(value) : "";
    }

    private static boolean looksLikeSpelExpression(String key) {
        return key.contains("#")
                || key.contains("'")
                || key.contains("+")
                || key.contains("T(")
                || key.contains("(");
    }

    private static Object defaultValueForReturnType(Class<?> returnType) {
        if (returnType == null || returnType == void.class || returnType == Void.class) {
            return null;
        }
        if (Optional.class.equals(returnType)) {
            return Optional.empty();
        }
        if (!returnType.isPrimitive()) {
            return null;
        }
        if (returnType == boolean.class) {
            return false;
        }
        if (returnType == byte.class) {
            return (byte) 0;
        }
        if (returnType == short.class) {
            return (short) 0;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        if (returnType == float.class) {
            return 0.0f;
        }
        if (returnType == double.class) {
            return 0.0d;
        }
        if (returnType == char.class) {
            return '\0';
        }
        return null;
    }
}
