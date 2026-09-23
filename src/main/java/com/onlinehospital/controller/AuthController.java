package com.onlinehospital.controller;

import com.onlinehospital.common.Result;
import com.onlinehospital.security.CurrentUserHolder;
import com.onlinehospital.security.RateLimit;
import com.onlinehospital.security.RequireRole;
import com.onlinehospital.service.auth.AuthService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录 / 注册 / 当前身份。
 *
 * 三个入口里只有前两个是匿名的（且是在 AuthFilter 里**逐个路径**列出来的），
 * {@code /me} 要求携带令牌 —— 注解写在这个方法上，而不是类上，
 * 因为类级注解会连 login/register 一起要求身份。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    public record LoginRequest(@NotBlank(message = "用户名不能为空") String username,
                               @NotBlank(message = "口令不能为空") String password) {
    }

    /**
     * 注册请求。**没有 role 字段**，且这不是疏漏 —— 见
     * {@link AuthService#register} 的注释：角色由服务端写死为 PATIENT。
     */
    public record RegisterRequest(@NotBlank(message = "用户名不能为空")
                                  @Size(min = 3, max = 64, message = "用户名长度需在 3~64 之间")
                                  String username,
                                  @NotBlank(message = "口令不能为空")
                                  @Size(min = 8, max = 64, message = "口令长度需在 8~64 之间")
                                  String password,
                                  @NotBlank(message = "姓名不能为空")
                                  @Size(max = 64, message = "姓名过长")
                                  String realName,
                                  @NotBlank(message = "手机号不能为空")
                                  @Pattern(regexp = "^1[3-9]\\d{9}$", message = "手机号格式不正确")
                                  String phone) {
    }

    /**
     * 登录。
     *
     * 限流按 IP 而不是按账号：这个入口上还没有身份可言。两个额度都定得比较宽
     * （突发 10 次、之后每秒 1 次），是因为「按 IP」在医院这种 NAT 出口下
     * 意味着候诊区几十个人共用一个桶 —— 收紧到个位数会把正常患者挡在门外，
     * 而它挡暴力破解的效果本来也有限（见 {@link RateLimit} 类注释里写的边界）。
     * 真要防住账号维度的爆破，得另做「按账号计失败次数并锁定」。
     */
    @PostMapping("/login")
    @RateLimit(usage = "auth:login", capacity = 10, refillPerSecond = 1, by = RateLimit.Subject.IP)
    public Result<AuthService.LoginResult> login(@Valid @RequestBody LoginRequest request) {
        return Result.ok(authService.login(request.username(), request.password()));
    }

    @PostMapping("/register")
    public Result<AuthService.LoginResult> register(@Valid @RequestBody RegisterRequest request) {
        return Result.ok(authService.register(request.username(), request.password(),
                request.realName(), request.phone()));
    }

    @GetMapping("/me")
    @RequireRole
    public Result<AuthService.Profile> me() {
        return Result.ok(authService.describe(CurrentUserHolder.requireUserId()));
    }
}
