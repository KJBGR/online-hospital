package com.onlinehospital.service.ocr;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

/**
 * 处方图片的落盘存储。二进制不入库，库里只放 {@code image_ref}。
 *
 * <b>路径完全由内容的 sha256 决定，一个字符都不来自调用方。</b> 这条是整个类存在的理由：
 * 只要文件名里有任何一部分来自请求（原始文件名、图片 id、患者填的什么），
 * 就必须写一遍「规范化之后是否还在根目录之下」的校验，而那种校验是历史上被绕过最多的一类。
 * 内容寻址把这个问题**消掉**而不是**防住** —— 没有输入，就没有注入面。
 *
 * <b>两级散列目录</b>（{@code ab/cd/<sha>.png}）：把几十万张图堆在一个目录里会让某些
 * 文件系统的查找退化成线性扫描。前四位分两级是最小代价的做法。
 *
 * <b>同 sha 覆盖写是幂等的，所以不判重。</b> 同一份字节写两次得到同一个文件，
 * 先查再写只会引入一个「查到之后被别人删掉」的窗口。
 *
 * <b>只有写、没有读。</b> 读回来要一个能返回二进制的接口，而本仓库的约定是
 * 「控制器一律返回 {@code Result<T>}」（HTTP 状态由 GlobalExceptionHandler 决定）。
 * 为了一个还不存在的展示页面破例不划算，所以读路径留到真有页面时再加。**加的时候
 * 必须带上 {@code normalize()} 后仍在 {@code root} 之下的校验** —— 今天这条之所以
 * 可以不写，只是因为写侧不接受任何外部输入，不是因为读侧天生安全。
 */
@Component
public class LocalImageStore {

    private static final Logger log = LoggerFactory.getLogger(LocalImageStore.class);

    private final Path root;

    public LocalImageStore(@Value("${app.ocr.storage-dir:./data/ocr-images}") String directory) {
        this.root = Paths.get(directory).toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException ex) {
            // 起不来比起得来但每张图都写失败好：后者要等到有人上传才发现。
            throw new IllegalStateException("处方图片目录无法创建: " + root + " —— " + ex.getMessage(), ex);
        }
        log.info("处方图片存储目录: {}", root);
    }

    /**
     * 存一份图片，返回 {@code image_ref}（相对 {@link #root} 的路径，正斜杠分隔）。
     *
     * {@code sha256} 由调用方算好传进来 —— 它同时是幂等键和存储路径，两处必须用同一个值，
     * 在这里再算一遍就为「两处算法不一致」留了缝。
     */
    public String store(byte[] bytes, String sha256, ImageFormat format) {
        String ref = refOf(sha256, format);
        Path target = root.resolve(ref);
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, bytes,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        } catch (IOException ex) {
            throw new BizException(ErrorCode.INTERNAL,
                    "处方图片写入失败（" + ref + "）: " + ex.getMessage(), ex);
        }
        return ref;
    }

    /** 存储路径。抽成静态方法是为了能单测——它不该依赖目录真的存在。 */
    static String refOf(String sha256, ImageFormat format) {
        return sha256.substring(0, 2) + "/" + sha256.substring(2, 4) + "/" + sha256 + "." + format.extension();
    }
}
