package com.onlinehospital.security;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;

import java.util.Optional;

/**
 * 请求级身份。由 AuthFilter 写入、在 finally 里清除。
 *
 * 不留「匿名默认值」：没登录就是 null，取不到就是取不到。
 * 早期版本这里返回一个 role=ANONYMOUS 的占位对象，结果是所有
 * 「先取当前用户再判权限」的代码都能拿到一个对象继续走下去 ——
 * 判断漏一处就是越权。null 会立刻炸，炸在开发期而不是线上。
 */
public final class CurrentUserHolder {

    private static final ThreadLocal<CurrentUser> HOLDER = new ThreadLocal<>();

    private CurrentUserHolder() {
    }

    public static void set(CurrentUser user) {
        HOLDER.set(user);
    }

    public static void clear() {
        HOLDER.remove();
    }

    public static Optional<CurrentUser> find() {
        return Optional.ofNullable(HOLDER.get());
    }

    /** 拿不到就抛 401。业务代码里「必须有身份」的地方用这个。 */
    public static CurrentUser require() {
        CurrentUser user = HOLDER.get();
        if (user == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return user;
    }

    public static Long requireUserId() {
        return require().userId();
    }
}
