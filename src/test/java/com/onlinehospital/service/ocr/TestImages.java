package com.onlinehospital.service.ocr;

import java.util.Arrays;

/**
 * 测试用的图片字节。
 *
 * 单独成一个文件而不是各测试类里各写一份，理由与审方那边的 {@code FakeAgent} 一样：
 * 现在有三个使用者（格式判定、落盘、识别服务），两份替身一旦漂移，
 * 一边测的是「识别真 PNG」，另一边测的是「识别那个刚好也能过 sniff 的东西」。
 *
 * <b>它们不是合法的图片文件，只是带有正确魔数的一段字节。</b> 这一层的代码按魔数分派，
 * 没有一处需要真的解码；造一张真 PNG 只会让测试依赖某个图片库，而那个依赖与
 * 「我们这一层判断对不对」无关。
 */
final class TestImages {

    private static final byte[] PNG_MAGIC = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final byte[] JPEG_MAGIC = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] WEBP_MAGIC = {'R', 'I', 'F', 'F', 0x24, 0x00, 0x00, 0x00, 'W', 'E', 'B', 'P'};

    private TestImages() {
    }

    static byte[] png() {
        return png(64);
    }

    /** {@code extraBytes} 用内容区分不同的图 —— 两个批次要算出不同的 sha 时靠它。 */
    static byte[] png(int extraBytes) {
        byte[] bytes = Arrays.copyOf(PNG_MAGIC, PNG_MAGIC.length + extraBytes);
        for (int i = PNG_MAGIC.length; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        return bytes;
    }

    static byte[] jpeg() {
        return Arrays.copyOf(JPEG_MAGIC, 32);
    }

    static byte[] webp() {
        return Arrays.copyOf(WEBP_MAGIC, 32);
    }

    /** 一段认不出格式的字节（例如用户传了个 PDF 或改了后缀的文本）。 */
    static byte[] notAnImage() {
        return "%PDF-1.7 not an image at all".getBytes();
    }
}
