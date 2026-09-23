package com.onlinehospital.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * 从 Authorization 头解出身份，写进 CurrentUserHolder，请求结束一定清掉。
 *
 * 注意这个 filter 不负责「拒绝」：没 token 也照样放行，只是 holder 里没东西。
 * 拒绝交给 PermissionAspect —— 收口在一处，避免出现
 * 「filter 里有一份白名单、注解上还有一份」这种两处真相。
 * filter 里的白名单只管一件事：静态资源与健康检查不做解析。
 */
@Component
@Order(1)
public class AuthFilter extends OncePerRequestFilter {

    private static final String HEADER = "Authorization";
    private static final String PREFIX = "Bearer ";

    private final TokenService tokenService;

    public AuthFilter(TokenService tokenService) {
        this.tokenService = tokenService;
    }

    /**
     * 完全不需要解析身份的确切路径。
     *
     * 这里刻意用**精确匹配**，而不是原先的 {@code startsWith("/api/auth/")}。
     * 前缀白名单有一个静默的越权口子：PermissionAspect 的切点只匹配带 @RequireRole 的
     * 方法/类，所以任何挂在这个前缀下、又忘了写 @RequireRole 的新接口是**完全匿名**的 ——
     * 没有 401、没有 403，就是谁都能调，而且不专门写测试就没人会发现。
     * /api/auth/me 就正好撞在这上面：它需要身份，却落在被跳过的前缀里，恒定 401。
     *
     * 精确列出「凭据进得来的那两个入口」之后，将来往 /api/auth/ 下加接口默认就是
     * 「需要身份」，失败方向是安全的那一侧。
     */
    private static final Set<String> ANONYMOUS_PATHS = Set.of(
            "/api/auth/login",
            "/api/auth/register",
            "/error");

    /**
     * 这个路径是否完全不需要解析身份。
     *
     * 暴露成 public 是给 {@code ControllerPermissionCoverageTest} 用的：那条测试要断言
     * 「每个没有 @RequireRole 的 handler 都在白名单里」。让它直接读这里，是为了不引入第二份
     * 白名单 —— 见类注释里 {@code /api/auth/me} 那个教训。
     */
    public static boolean isAnonymousPath(String path) {
        return ANONYMOUS_PATHS.contains(path);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/actuator/") || isAnonymousPath(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        try {
            String header = request.getHeader(HEADER);
            if (header != null && header.startsWith(PREFIX)) {
                String token = header.substring(PREFIX.length()).trim();
                tokenService.verify(token).ifPresent(CurrentUserHolder::set);
            }
            chain.doFilter(request, response);
        } finally {
            // 线程池复用线程，不清就是下个请求带着上个请求的身份跑
            CurrentUserHolder.clear();
        }
    }
}
