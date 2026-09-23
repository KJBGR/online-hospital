package com.onlinehospital.service.auth;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.DoctorProfile;
import com.onlinehospital.domain.entity.SysUser;
import com.onlinehospital.domain.enums.DoctorTitle;
import com.onlinehospital.domain.enums.UserRole;
import com.onlinehospital.domain.enums.UserStatus;
import com.onlinehospital.repository.DoctorProfileRepository;
import com.onlinehospital.repository.SysUserRepository;
import com.onlinehospital.security.PasswordHasher;
import com.onlinehospital.security.TokenService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * 登录与注册。
 *
 * 两条安全性质贯穿这个类，都是「不区分」：
 *
 * 1. <b>不区分「账号不存在」「口令不对」「账号被停用」</b> —— 对外一律同一个错误。
 *    TokenService 对「token 过期」和「签名不对」也是这么处理的，理由相同：
 *    对客户端没有意义，对攻击者是有用的信息。
 *    代价要说清楚：真的被停用的用户看到的是「用户名或口令错误」，会来问客服。
 *    这是刻意接受的 —— 真实原因记在服务端日志里，排查不受影响。
 *
 * 2. <b>账号不存在时也要跑满一遍口令哈希</b>。少了这一步，「用户名不存在」几乎是立即返回，
 *    而真实账号要走满 12 万轮 PBKDF2，响应时间差本身就是一枚用户名枚举探针。
 *    所以构造时先算一个诱饵哈希，查不到用户就拿它陪跑。
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final SysUserRepository userRepository;
    private final DoctorProfileRepository doctorProfileRepository;
    private final PasswordHasher passwordHasher;
    private final TokenService tokenService;

    /** 账号不存在时用来陪跑的哈希，见类注释第 2 条。 */
    private final String decoyHash;

    public AuthService(SysUserRepository userRepository,
                       DoctorProfileRepository doctorProfileRepository,
                       PasswordHasher passwordHasher,
                       TokenService tokenService) {
        this.userRepository = userRepository;
        this.doctorProfileRepository = doctorProfileRepository;
        this.passwordHasher = passwordHasher;
        this.tokenService = tokenService;
        this.decoyHash = passwordHasher.hash("decoy");
    }

    /**
     * 登录结果。
     *
     * 刻意**不返回 {@link SysUser} 实体**：它的 passwordHash 字段一旦被某条链路顺手序列化出去，
     * 就是一次口令哈希泄漏，而这个错误不会有任何测试报红。这里逐个字段抄出来，
     * 「泄漏不了」是结构上的，不靠记得别写。
     */
    public record Profile(Long userId,
                          String username,
                          String realName,
                          UserRole role,
                          Long departmentId,
                          DoctorTitle title) {
    }

    /**
     * 登录/注册的响应 = 身份信息 + 新签发的令牌。
     *
     * 把 Profile 单独拆出来是为了 {@code /api/auth/me}：它要的是同一份身份信息，
     * 但**不该顺带签一个新 token** —— 令牌是从请求头来的，让一个查询接口签发令牌
     * 既白算一次 HMAC，也让「哪儿能拿到 token」这件事变得不止一处。
     */
    public record LoginResult(String token, long expiresInSeconds, Profile profile) {
    }

    @Transactional(readOnly = true)
    public LoginResult login(String username, String rawPassword) {
        Optional<SysUser> found = userRepository.findByUsername(username);

        if (found.isEmpty()) {
            // 陪跑：让这一支的耗时与「口令不对」那一支对齐
            passwordHasher.matches(rawPassword, decoyHash);
            throw badCredentials(username, "账号不存在");
        }

        SysUser user = found.get();
        if (!passwordHasher.matches(rawPassword, user.getPasswordHash())) {
            throw badCredentials(username, "口令不匹配");
        }
        if (user.getStatus() != UserStatus.ACTIVE) {
            throw badCredentials(username, "账号状态为 " + user.getStatus());
        }

        log.info("登录成功 userId={} username={} role={}", user.getId(), user.getUsername(), user.getRole());
        return issue(user);
    }

    /**
     * 患者自助注册。
     *
     * <b>角色不接受请求方指定</b>，永远写 PATIENT。让调用方传 role 是这类接口最经典的提权入口：
     * 请求体里加一个 {@code "role":"ADMIN"} 就能拿到全部权限，而且接口看起来完全正常。
     * 医生与药师账号只能由管理员开通。
     */
    @Transactional
    public LoginResult register(String username, String rawPassword, String realName, String phone) {
        if (userRepository.existsByUsername(username)) {
            throw new BizException(ErrorCode.CONFLICT, "用户名已被占用");
        }
        if (userRepository.existsByPhone(phone)) {
            throw new BizException(ErrorCode.CONFLICT, "该手机号已注册");
        }

        SysUser user = new SysUser();
        user.setUsername(username);
        user.setPasswordHash(passwordHasher.hash(rawPassword));
        user.setRealName(realName);
        user.setPhone(phone);
        user.setRole(UserRole.PATIENT);
        user.setStatus(UserStatus.ACTIVE);

        SysUser saved;
        try {
            saved = userRepository.saveAndFlush(user);
        } catch (DataIntegrityViolationException ex) {
            // 上面的两个 exists 检查与这里的写入之间有窗口，并发注册会双双通过检查，
            // 最终由唯一索引拦下 —— 这不是异常情况，是正常竞争，翻译成 409 即可。
            // 必须抛而不能 return：事务已被标记回滚，继续往下走会在提交时报
            // UnexpectedRollbackException，把「用户名重复」伪装成 500。
            throw new BizException(ErrorCode.CONFLICT, "用户名或手机号已被占用");
        }

        log.info("注册成功 userId={} username={}", saved.getId(), saved.getUsername());
        return issue(saved);
    }

    /** 当前登录者的信息。不签发令牌 —— 见 {@link LoginResult} 的注释。 */
    @Transactional(readOnly = true)
    public Profile describe(Long userId) {
        SysUser user = userRepository.findById(userId)
                .orElseThrow(() -> new BizException(ErrorCode.UNAUTHORIZED, "账号不存在或已被删除"));
        return profileOf(user);
    }

    private LoginResult issue(SysUser user) {
        return new LoginResult(tokenService.issue(user.getId(), user.getRole()),
                tokenService.ttl().toSeconds(),
                profileOf(user));
    }

    private Profile profileOf(SysUser user) {
        // 只有医生才去查档案：给患者和药师多查一次库，是纯粹的浪费
        Long departmentId = null;
        DoctorTitle title = null;
        if (user.getRole() == UserRole.DOCTOR) {
            Optional<DoctorProfile> profile = doctorProfileRepository.findByUserId(user.getId());
            if (profile.isPresent()) {
                departmentId = profile.get().getDepartmentId();
                title = profile.get().getTitle();
            } else {
                // 角色是医生却没有档案：能登录，但没有科室，后续「按科室分诊」会处处落空。
                // 这种数据不一致必须吼一声，不然会以「这个医生怎么什么都看不到」的形式慢慢暴露。
                log.warn("医生账号缺少 doctor_profile，科室相关功能将不可用 userId={}", user.getId());
            }
        }
        return new Profile(user.getId(), user.getUsername(), user.getRealName(),
                user.getRole(), departmentId, title);
    }

    private BizException badCredentials(String username, String realReason) {
        log.warn("登录失败 username={} 原因={}", username, realReason);
        return new BizException(ErrorCode.UNAUTHORIZED, "用户名或口令错误");
    }
}
