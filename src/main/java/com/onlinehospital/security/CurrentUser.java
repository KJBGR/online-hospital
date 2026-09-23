package com.onlinehospital.security;

import com.onlinehospital.domain.enums.UserRole;

/** 当前请求的身份。只有认证通过才会出现在 CurrentUserHolder 里。 */
public record CurrentUser(Long userId, UserRole role) {

    public boolean is(UserRole... candidates) {
        for (UserRole candidate : candidates) {
            if (candidate == role) {
                return true;
            }
        }
        return false;
    }
}
