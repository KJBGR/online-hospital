package com.onlinehospital.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 内容哈希。
 *
 * <p>两个用途，都是「用内容本身给东西命名」：
 * <ul>
 *   <li>处方图片的落盘路径（{@code LocalImageStore} 的 {@code refOf}）——
 *       同一份字节永远同名，重复上传幂等覆盖，且路径里不含任何请求带来的字符串；</li>
 *   <li>分诊结论缓存的 Redis 键 —— 键名会被原样打印到慢日志和监控里，
 *       而症状是患者自述，不该以原文形态出现在那里。</li>
 * </ul>
 *
 * <p>抽成一个类而不是各写一份，是因为这两处的**契约必须是同一个**：哪天有人
 * 换了算法或改了大小写，只改一处的话，另一边会静默地再也命中不了 —— 缓存永不命中
 * 不报错，只会一直花模型的钱。
 *
 * <p>返回小写十六进制、定长 64 字符。
 */
public final class Hashes {

    private Hashes() {
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            // SHA-256 是 JDK 必须实现的算法，走到这里说明运行环境被改坏了
            throw new IllegalStateException("运行环境缺少 SHA-256", ex);
        }
    }

    public static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }
}
