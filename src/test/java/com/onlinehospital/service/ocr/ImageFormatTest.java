package com.onlinehospital.service.ocr;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 格式判定。
 *
 * <b>这些用例全部围绕「按字节，不按声明」这一条。</b> 判错了不会报错，它会一路走到模型那里 ——
 * 而模型收到一个解码不了的东西时的表现取决于它自己，可能是 400，也可能是「我看不清这张图」。
 * 后者会被我们的 fail-closed 逻辑记成一次识别失败，看起来完全正常。
 */
class ImageFormatTest {

    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};
    private static final byte[] WEBP = {'R', 'I', 'F', 'F', 0x24, 0x00, 0x00, 0x00, 'W', 'E', 'B', 'P'};
    private static final byte[] GIF = {'G', 'I', 'F', '8', '9', 'a'};

    @Test
    @DisplayName("三种支持的格式按魔数认出，且 mediaType 与扩展名是一对固定的搭配")
    void sniffsTheThreeSupportedFormats() {
        assertThat(ImageFormat.sniff(PNG)).contains(ImageFormat.PNG);
        assertThat(ImageFormat.sniff(JPEG)).contains(ImageFormat.JPEG);
        assertThat(ImageFormat.sniff(WEBP)).contains(ImageFormat.WEBP);

        assertThat(ImageFormat.PNG.mediaType()).isEqualTo("image/png");
        assertThat(ImageFormat.PNG.extension()).isEqualTo("png");
        assertThat(ImageFormat.JPEG.mediaType()).isEqualTo("image/jpeg");
        assertThat(ImageFormat.WEBP.mediaType()).isEqualTo("image/webp");
    }

    @Test
    @DisplayName("认不出来返回空，不抛异常 —— 那是入参校验失败，该翻成 400 而不是 500")
    void unsupportedBytesAreEmptyNotAnException() {
        assertThat(ImageFormat.sniff(GIF)).isEmpty();
        assertThat(ImageFormat.sniff("PKzip".getBytes())).isEmpty();
        assertThat(ImageFormat.sniff(null)).isEmpty();
        assertThat(ImageFormat.sniff(new byte[0])).isEmpty();
    }

    @Test
    @DisplayName("RIFF 开头的别的容器（wav/avi）不算 WEBP —— 只看头四个字节会把它们放进来")
    void riffContainersOtherThanWebpAreRejected() {
        byte[] wav = {'R', 'I', 'F', 'F', 0x24, 0x00, 0x00, 0x00, 'W', 'A', 'V', 'E'};

        assertThat(ImageFormat.sniff(wav)).isEmpty();
        // 长度刚好卡在需要看第 8-11 字节的位置上时不能越界
        assertThat(ImageFormat.sniff(new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0})).isEmpty();
        assertThat(ImageFormat.sniff(new byte[]{'R', 'I', 'F', 'F'})).isEmpty();
    }

    @Test
    @DisplayName("被截断的魔数不认 —— 只匹配前两三个字节会让任意文件通过")
    void truncatedMagicIsRejected() {
        assertThat(ImageFormat.sniff(new byte[]{(byte) 0x89, 'P', 'N', 'G'})).isEmpty();
        assertThat(ImageFormat.sniff(new byte[]{(byte) 0xFF, (byte) 0xD8})).isEmpty();
    }

    @Test
    @DisplayName("魔数之后的字节不参与判定：认的是「这是不是一张 JPEG」，不是「这张 JPEG 合不合法」")
    void everythingAfterTheMagicIsIrrelevant() {
        byte[] jpegWithGarbageTail = new byte[1024];
        System.arraycopy(JPEG, 0, jpegWithGarbageTail, 0, JPEG.length);

        // 解码能不能成功是模型侧的事。我们这一层的职责只有「按魔数分派」，
        // 顺手做白名单之外的事会让失败原因变得含糊。
        assertThat(ImageFormat.sniff(jpegWithGarbageTail)).contains(ImageFormat.JPEG);
    }

    @Test
    @DisplayName("sniff 不做长度假设：任意长度的输入都不越界")
    void sniffNeverIndexesOutOfBounds() {
        for (int length = 0; length <= WEBP.length + 1; length++) {
            byte[] prefix = new byte[length];
            System.arraycopy(WEBP, 0, prefix, 0, Math.min(length, WEBP.length));
            Optional<ImageFormat> format = ImageFormat.sniff(prefix);
            // 只有完整的 WEBP 头才该被认出来
            assertThat(format.isPresent()).isEqualTo(length >= WEBP.length);
        }
    }
}
