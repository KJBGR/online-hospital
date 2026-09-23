package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.SysUser;
import com.onlinehospital.domain.enums.UserRole;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface SysUserRepository extends JpaRepository<SysUser, Long> {

    Optional<SysUser> findByUsername(String username);

    boolean existsByUsername(String username);

    boolean existsByPhone(String phone);

    List<SysUser> findByRole(UserRole role);
}
