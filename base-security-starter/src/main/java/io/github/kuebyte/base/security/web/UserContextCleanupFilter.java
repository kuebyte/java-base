package io.github.kuebyte.base.security.web;

import io.github.kuebyte.base.security.context.UserContextHolder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 请求结束兜底清理过滤器：无论后续拦截器或控制器是否抛出异常，均在 {@code finally} 中清除
 * {@link UserContextHolder}，防止 Servlet 线程池复用造成用户身份串扰或内存泄漏。
 */
public class UserContextCleanupFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        try {
            filterChain.doFilter(request, response);
        } finally {
            UserContextHolder.clear();
        }
    }
}
