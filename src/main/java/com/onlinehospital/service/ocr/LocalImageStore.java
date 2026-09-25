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
 * <b>写侧的路径完全由 sha256 决定，读侧不是。</b> 这一条看着自相矛盾，其实是同一个事实的两面：
 * 写的时候引用是我们自己拼的，而读的时候引用来自 {@code prescription_ocr.image_ref} 那一列 ——
 * 它今天确实是写侧存进去的值，但 {@link #read} 的入参类型是 {@code String}，
 * 任何将来能把它填上的人都能往里写 {@code ../../}。所以读侧**必须**做那层校验，
 * 而写侧做了也只是重复一遍。这是「校验放在边界上」而不是「放在看起来危险的地方」。
 *
 * <p>{@link #read} 的存在也让「同 sha 覆盖写」这个选择的代价显出来了：内容寻址意味着
 * 换一张内容相同的图不会产生新文件，删除任何一条 {@code prescription_ocr} 记录
 * 都不会让文件消失 —— 文件的生命周期与记录的生命周期是**两件事**。
 * 目前没有清理任务，磁盘会一直涨；这是已知的，不是漏掉的。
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

    /**
     * 按 {@code image_ref} 读回图片字节。
     *
     * <p><b>先规范化、再确认它没跑出根目录，缺一不可。</b> 只用 {@code root.resolve(ref)}
     * 是不够的：{@code "../.."} 这种引用解析出来就是根目录之外的真实路径。
     * {@code normalize()} 把 {@code ..} 与多余的斜杠折叠掉，之后才能在字面上比较前缀。
     * 比较用 {@code startsWith} 而不是 {@code String.startsWith} —— 后者会让
     * {@code /data/ocr-images-x} 通过 {@code /data/ocr-images} 的检查。
     *
     * @throws BizException {@code NOT_FOUND} —— 引用越界、文件不存在、或不是一个可读的普通文件。
     *         三种都归 404：前两种对外就是「没有这张图」，而把越界单列成 403
     *         等于告诉调用方「你猜中了一个目录名」。日志里会区分，响应里不区分。
     */
    public byte[] read(String ref) {
        if (ref == null || ref.isBlank()) {
            throw new BizException(ErrorCode.NOT_FOUND, "图片引用为空");
        }
        Path target = root.resolve(ref).normalize();
        if (!target.startsWith(root) || !Files.isRegularFile(target)) {
            log.warn("按引用读图片失败 ref={} 解析后={} 根目录={}", ref, target, root);
            throw new BizException(ErrorCode.NOT_FOUND, "图片不存在");
        }
        try {
            return Files.readAllBytes(target);
        } catch (IOException ex) {
            // 文件刚才还在（上面查过 isRegularFile），现在读不出来了 —— 权限或磁盘的问题。
            // 对外仍是 404（对调用方来说就是拿不到图），但日志里要留下真正的原因。
            throw new BizException(ErrorCode.NOT_FOUND, "图片读取失败", ex);
        }
    }

    /** 存储路径。抽成静态方法是为了能单测——它不该依赖目录真的存在。 */
    static String refOf(String sha256, ImageFormat format) {
        return sha256.substring(0, 2) + "/" + sha256.substring(2, 4) + "/" + sha256 + "." + format.extension();
    }
}
