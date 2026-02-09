package io.github.kuebyte.base.security.web;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Controller 方法参数注解：自动从 {@link io.github.kuebyte.base.security.context.UserContextHolder}
 * 注入当前请求用户上下文，消除手接 {@code HttpServletRequest} 的样板代码。
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface CurrentUser {

    /**
     * 是否要求当前请求必须已认证（默认 true；为 true 且未登录时抛出 401 BusinessException，为 false 时允许注入 null）。
     */
    boolean required() default true;
}
