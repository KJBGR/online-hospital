package com.onlinehospital.service.ocr;

import java.util.Optional;

/**
 * 允许上传的图片格式，按**字节魔数**判定。
 *
 * <b>不认上传声明的 {@code Content-Type}，也不认文件名后缀。</b> 两者都由客户端提供，
 * 采信它们等于让调用方告诉我们「该用什么去解析这份字节」—— 一个声称是 image/png 的
 * 任意文件照样能过。魔数是我们唯一能自己核实的东西，也是这一层唯一有意义的校验。
 *
 * <b>{@code mediaType} 与 {@code extension} 绑在同一个常量上。</b> 它们是同一件事的两个
 * 投影，拆成两份（两个字段、两条配置、两处 switch）迟早会漂 —— 漂了之后的表现是
 * 「PNG 的字节配上 .jpg 的扩展名」，而模型侧报的是解码失败，错误消息会指向图片本身。
 *
 * <b>只收三种格式。</b> 每多一种就是模型侧解码器的一条路径，而本项目里没有一种
 * 消费者的需要它 —— 手机拍照是 JPEG，截图是 PNG，微信/浏览器另存也落在这三类。
 * 要加，加的是「谁在传这种格式」这个理由，不是「顺手支持一下」。
 */
public enum ImageFormat {

    PNG("image/png", "png"),
    JPEG("image/jpeg", "jpg"),
    WEBP("image/webp", "webp");

    /** PNG 的 8 字节签名，前两字节就把高位字节写全了 —— 少一个 0x89 会让它和别的格式撞。 */
    private static final byte[] PNG_MAGIC = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final byte[] JPEG_MAGIC = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] RIFF_MAGIC = {'R', 'I', 'F', 'F'};
    private static final byte[] WEBP_MAGIC = {'W', 'E', 'B', 'P'};

    /** RIFF 是容器格式（wav/avi 也用），靠第 8-11 字节的 'WEBP' 才算数。 */
    private static final int WEBP_FORM_OFFSET = 8;

    private final String mediaType;
    private final String extension;

    ImageFormat(String mediaType, String extension) {
        this.mediaType = mediaType;
        this.extension = extension;
    }

    /**
     * 按字节判定格式。认不出来返回空 —— **不抛异常**：
     * 「这不是我们支持的图片」是一次正常的入参校验失败，调用方要把它翻成 400 与一句人话，
     * 而不是让一个异常穿到全局处理器变成 500。
     */
    public static Optional<ImageFormat> sniff(byte[] bytes) {
        if (bytes == null) {
            return Optional.empty();
        }
        if (startsWith(bytes, PNG_MAGIC)) {
            return Optional.of(PNG);
        }
        if (startsWith(bytes, JPEG_MAGIC)) {
            return Optional.of(JPEG);
        }
        // 顺序有讲究：GIF 的魔数是 "GIF8"，与这里三者都不冲突，所以「不支持的格式」
        // 只能得到空值，而不是被误判成某一种。
        if (startsWith(bytes, RIFF_MAGIC) && startsWith(bytes, WEBP_MAGIC, WEBP_FORM_OFFSET)) {
            return Optional.of(WEBP);
        }
        return Optional.empty();
    }

    public String mediaType() {
        return mediaType;
    }

    public String extension() {
        return extension;
    }

    private static boolean startsWith(byte[] bytes, byte[] magic) {
        return startsWith(bytes, magic, 0);
    }

    private static boolean startsWith(byte[] bytes, byte[] magic, int offset) {
        if (bytes.length < offset + magic.length) {
            return false;
        }
        for (int i = 0; i < magic.length; i++) {
            if (bytes[offset + i] != magic[i]) {
                return false;
            }
        }
        return true;
    }
}
