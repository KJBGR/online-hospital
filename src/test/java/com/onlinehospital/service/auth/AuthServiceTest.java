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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Duration;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 登录/注册里那些「集成测试碰不到」的分支。
 *
 * 共同点：这些分支都是**数据或时序的边角**——医生缺档案、并发注册撞唯一索引、
 * 患者走的是不需要档案的路径。它们在正常数据下永远不会执行，
 * 恰恰因此最容易被写成「静默地把问题咽下去」。
 */
@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock
    private SysUserRepository userRepository;
    @Mock
    private DoctorProfileRepository doctorProfileRepository;
    @Mock
    private PasswordHasher passwordHasher;
    @Mock
    private TokenService tokenService;

    private AuthService service;

    @BeforeEach
    void setUp() {
        lenient().when(tokenService.issue(anyLong(), any())).thenReturn("token");
        lenient().when(tokenService.ttl()).thenReturn(Duration.ofHours(12));
        service = new AuthService(userRepository, doctorProfileRepository, passwordHasher, tokenService);
    }

    @Test
    @DisplayName("医生缺 doctor_profile：能登录，但科室为空 —— 不抛异常，也不假装有科室")
    void doctorWithoutProfileLogsInWithNoDepartment() {
        SysUser doctor = user(1L, UserRole.DOCTOR);
        when(userRepository.findByUsername("doctor1")).thenReturn(Optional.of(doctor));
        when(passwordHasher.matches("pw", "hash")).thenReturn(true);
        when(doctorProfileRepository.findByUserId(1L)).thenReturn(Optional.empty());

        AuthService.Profile profile = service.login("doctor1", "pw").profile();

        assertThat(profile.role()).isEqualTo(UserRole.DOCTOR);
        assertThat(profile.departmentId()).isNull();
        assertThat(profile.title()).isNull();
    }

    @Test
    @DisplayName("患者登录不去查医生档案 —— 那次查询对患者没有任何意义")
    void patientsDoNotTriggerAProfileLookup() {
        SysUser patient = user(2L, UserRole.PATIENT);
        when(userRepository.findByUsername("patient1")).thenReturn(Optional.of(patient));
        when(passwordHasher.matches("pw", "hash")).thenReturn(true);

        service.login("patient1", "pw");

        verify(doctorProfileRepository, never()).findByUserId(anyLong());
    }

    @Test
    @DisplayName("科室与职称确实是从档案里带出来的，不是写死的")
    void departmentAndTitleComeFromTheProfile() {
        SysUser doctor = user(1L, UserRole.DOCTOR);
        when(userRepository.findByUsername("doctor1")).thenReturn(Optional.of(doctor));
        when(passwordHasher.matches("pw", "hash")).thenReturn(true);
        DoctorProfile profile = new DoctorProfile();
        profile.setUserId(1L);
        profile.setDepartmentId(77L);
        profile.setTitle(DoctorTitle.ASSOCIATE_CHIEF);
        when(doctorProfileRepository.findByUserId(1L)).thenReturn(Optional.of(profile));

        AuthService.Profile result = service.login("doctor1", "pw").profile();

        assertThat(result.departmentId()).isEqualTo(77L);
        assertThat(result.title()).isEqualTo(DoctorTitle.ASSOCIATE_CHIEF);
    }

    @Test
    @DisplayName("账号不存在时也要跑一遍口令哈希 —— 否则「立即返回」本身就是用户名枚举探针")
    void aMissingUserStillCostsOneHashComputation() {
        when(userRepository.findByUsername("ghost")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.login("ghost", "pw"))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);

        // 关键在于「被调用了」——耗时与真实账号那一支对齐靠的就是这一次陪跑
        verify(passwordHasher).matches(anyString(), any());
    }

    @Test
    @DisplayName("停用账号：口令对也不放行，且错误与口令错完全一致")
    void aDisabledAccountIsRejectedWithTheGenericError() {
        SysUser disabled = user(3L, UserRole.PATIENT);
        disabled.setStatus(UserStatus.DISABLED);
        when(userRepository.findByUsername("p")).thenReturn(Optional.of(disabled));
        when(passwordHasher.matches("pw", "hash")).thenReturn(true);

        assertThatThrownBy(() -> service.login("p", "pw"))
                .isInstanceOf(BizException.class)
                .hasMessage("用户名或口令错误");
    }

    @Test
    @DisplayName("注册：角色由服务端写死为 PATIENT")
    void registrationAlwaysLandsOnPatient() {
        when(userRepository.existsByUsername("newbie")).thenReturn(false);
        when(userRepository.existsByPhone("13800000000")).thenReturn(false);
        when(userRepository.saveAndFlush(any())).thenAnswer(invocation -> {
            SysUser saved = invocation.getArgument(0);
            saved.setId(9L);
            return saved;
        });

        AuthService.Profile profile = service.register("newbie", "pw", "新人", "13800000000").profile();

        assertThat(profile.role()).isEqualTo(UserRole.PATIENT);
    }

    @Test
    @DisplayName("注册撞唯一索引（并发窗口）：翻译成 409，而不是漏成 500")
    void theRegistrationRaceBecomesAConflict() {
        when(userRepository.existsByUsername("newbie")).thenReturn(false);
        when(userRepository.existsByPhone("13800000000")).thenReturn(false);
        when(userRepository.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("uk_user_username"));

        // 两个 exists 检查与写入之间有窗口，并发注册会双双通过检查，
        // 最终由唯一索引拦下 —— 这是正常竞争，不是服务器故障。
        assertThatThrownBy(() -> service.register("newbie", "pw", "新人", "13800000000"))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.CONFLICT);
    }

    @Test
    @DisplayName("describe：账号已被删除 → 401，不是 500，也不是空对象")
    void describeFailsWhenTheAccountIsGone() {
        when(userRepository.findById(404L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.describe(404L))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).errorCode())
                .isEqualTo(ErrorCode.UNAUTHORIZED);
    }

    @Test
    @DisplayName("令牌里的有效期就是 TokenService 的 TTL，不是另抄一份数字")
    void expiryMirrorsTheTokenServiceTtl() {
        when(tokenService.ttl()).thenReturn(Duration.ofMinutes(30));
        SysUser patient = user(2L, UserRole.PATIENT);
        when(userRepository.findByUsername("patient1")).thenReturn(Optional.of(patient));
        when(passwordHasher.matches("pw", "hash")).thenReturn(true);

        assertThat(service.login("patient1", "pw").expiresInSeconds()).isEqualTo(1800L);
    }

    private static SysUser user(Long id, UserRole role) {
        SysUser user = new SysUser();
        user.setId(id);
        user.setUsername("u" + id);
        user.setRealName("测试");
        user.setPhone("1380000000" + id);
        user.setPasswordHash("hash");
        user.setRole(role);
        user.setStatus(UserStatus.ACTIVE);
        return user;
    }
}
