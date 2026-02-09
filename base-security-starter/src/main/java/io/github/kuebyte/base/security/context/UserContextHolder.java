package io.github.kuebyte.base.security.context;

import io.github.kuebyte.base.core.exception.BusinessException;

import java.util.Optional;

/**
 * 基于 {@link ThreadLocal} 的当前请求用户上下文持有器。
 * <p>
 * Servlet 场景下由 {@code UserContextCleanupFilter} 在请求结束时兜底清理，
 * 异步/虚拟线程场景下由 {@link ContextPropagatingTaskDecorator} 自动透传与恢复。
 */
public final class UserContextHolder {

    private static final ThreadLocal<UserContext> HOLDER = new ThreadLocal<>();

    private UserContextHolder() {
    }

    /**
     * 绑定当前线程的用户上下文；传入 {@code null} 等价于 {@link #clear()}。
     */
    public static void set(UserContext context) {
        if (context == null) {
            HOLDER.remove();
            return;
        }
        HOLDER.set(context);
    }

    /**
     * 获取当前线程绑定的用户上下文（未绑定时返回 {@code null}）。
     */
    public static UserContext get() {
        return HOLDER.get();
    }

    /**
     * 以 {@link Optional} 形式获取当前线程用户上下文。
     */
    public static Optional<UserContext> getOptional() {
        return Optional.ofNullable(HOLDER.get());
    }

    /**
     * 获取当前已认证用户上下文；未登录、未认证或用户 ID 非法时统一抛出 401 {@link BusinessException}。
     */
    public static UserContext require() {
        UserContext context = HOLDER.get();
        if (context == null
                || !context.isAuthenticated()
                || context.getUserId() == null
                || context.getUserId() <= 0L) {
            throw BusinessException.unauthorized("未登录或认证凭证无效");
        }
        return context;
    }

    /**
     * 清除当前线程的用户上下文，防止线程池复用造成上下文串扰或内存泄漏。
     */
    public static void clear() {
        HOLDER.remove();
    }
}
