package io.github.kuebyte.base.security.context;

import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;

import java.util.Map;

/**
 * 跨异步线程 / JDK 21 虚拟线程上下文透传装饰器：
 * 在提交任务时快照调用方线程的 {@link UserContext} 与 SLF4J {@link MDC}，
 * 在工作线程执行前注入、执行后无条件恢复工作线程原有状态，防止上下文泄漏或串扰。
 */
public class ContextPropagatingTaskDecorator implements TaskDecorator {

    @Override
    public Runnable decorate(Runnable runnable) {
        if (runnable == null) {
            return null;
        }
        UserContext capturedUser = UserContextHolder.get();
        Map<String, String> capturedMdc = MDC.getCopyOfContextMap();

        return () -> {
            UserContext previousUser = UserContextHolder.get();
            Map<String, String> previousMdc = MDC.getCopyOfContextMap();
            try {
                applyUserContext(capturedUser);
                applyMdc(capturedMdc);
                runnable.run();
            } finally {
                applyUserContext(previousUser);
                applyMdc(previousMdc);
            }
        };
    }

    private static void applyUserContext(UserContext context) {
        if (context == null) {
            UserContextHolder.clear();
        } else {
            UserContextHolder.set(context);
        }
    }

    private static void applyMdc(Map<String, String> contextMap) {
        if (contextMap == null || contextMap.isEmpty()) {
            MDC.clear();
        } else {
            MDC.setContextMap(contextMap);
        }
    }
}
