package com.onlinehospital.service.ocr;

import com.onlinehospital.common.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 图片落盘。
 *
 * 要钉的是一条**结构性**性质：路径完全由内容的 sha256 决定，一个字符都不来自调用方。
 * 这条一旦破了（有人为了「保留原始文件名」往路径里拼了一个请求里的字符串），
 * 就轮到「规范化后是否还在根目录之下」那类校验上场 —— 而那是历史上被绕过最多的一类。
 */
class LocalImageStoreTest {

    private static final String SHA = "a3f1c9e0b7d24f6885c1a0e3b9d7f2c4a8e6b0d3f1c7a9e2b4d6f8a0c2e4b6d8";

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("落盘路径由 sha 决定：两级散列目录 + 原名，前缀取自哈希本身")
    void theReferenceIsDerivedFromTheHash() {
        assertThat(LocalImageStore.refOf(SHA, ImageFormat.PNG))
                .isEqualTo("a3/f1/" + SHA + ".png");
        assertThat(LocalImageStore.refOf(SHA, ImageFormat.JPEG)).endsWith(".jpg");
    }

    @Test
    @DisplayName("同一份字节存两次：同一个路径、内容不变（幂等，所以不需要「先查再写」）")
    void storingTheSameContentTwiceIsIdempotent() throws Exception {
        LocalImageStore store = new LocalImageStore(tempDir.toString());
        byte[] image = TestImages.png();

        String first = store.store(image, SHA, ImageFormat.PNG);
        String second = store.store(image, SHA, ImageFormat.PNG);

        assertThat(second).isEqualTo(first);
        assertThat(Files.readAllBytes(tempDir.resolve(first))).isEqualTo(image);
    }

    @Test
    @DisplayName("不同内容落在不同路径 —— 复用是靠 sha 撞上的，不是靠路径复用")
    void differentContentGoesToDifferentFiles() {
        LocalImageStore store = new LocalImageStore(tempDir.toString());
        String other = "b".repeat(64);

        assertThat(store.store(TestImages.png(), SHA, ImageFormat.PNG))
                .isNotEqualTo(store.store(TestImages.png(), other, ImageFormat.PNG));
    }

    @Test
    @DisplayName("目录不存在时自动建出来，包括两级散列目录")
    void missingDirectoriesAreCreated() {
        Path nested = tempDir.resolve("a/b/c");
        LocalImageStore store = new LocalImageStore(nested.toString());

        String ref = store.store(TestImages.png(), SHA, ImageFormat.PNG);

        assertThat(nested.resolve(ref)).exists();
    }

    @Test
    @DisplayName("目录建不出来就在构造期抛 —— 起不来比起得来但每张图都写失败好")
    void anUnusableDirectoryFailsAtConstruction() throws Exception {
        Path file = tempDir.resolve("not-a-directory");
        Files.writeString(file, "x");

        assertThatThrownBy(() -> new LocalImageStore(file.toString()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("处方图片目录无法创建");
    }

    @Test
    @DisplayName("写入失败报成业务异常而不是 500，消息里带上路径")
    void aFailedWriteIsABusinessError() throws Exception {
        Path readOnly = tempDir.resolve("readonly");
        Files.createDirectories(readOnly);
        LocalImageStore store = new LocalImageStore(readOnly.toString());
        // 把 sha 目录的位置先占成一个文件，写入必然失败
        Files.writeString(readOnly.resolve("a3"), "occupied");

        assertThatThrownBy(() -> store.store(TestImages.png(), SHA, ImageFormat.PNG))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("处方图片写入失败");
    }

    // ---------- 以下为读侧。写侧那条「路径不来自调用方」的性质在 read 上不成立，
    // ---------- 所以校验必须落在这里，见 LocalImageStore.read 的 Javadoc。

    @Test
    @DisplayName("存进去再读回来，一字节不差 —— 这是 read 存在的全部意义")
    void whatWasStoredComesBackByteForByte() {
        LocalImageStore store = new LocalImageStore(tempDir.toString());
        byte[] image = TestImages.png();

        String ref = store.store(image, SHA, ImageFormat.PNG);
        assertThat(store.read(ref)).isEqualTo(image);
    }

    @Test
    @DisplayName("路径穿越被拒：../ 解析到根目录之外，一律 404")
    void traversalOutOfTheRootIsRefused() throws Exception {
        LocalImageStore store = new LocalImageStore(tempDir.resolve("images").toString());
        // 根目录之外放一个真文件。若校验失效，下面的读会成功 —— 断言才有意义
        Path outside = tempDir.resolve("secret.txt");
        Files.writeString(outside, "不该被读到");

        assertThatThrownBy(() -> store.read("../secret.txt"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("图片不存在");
        // 也确认它确实存在，否则上面那条断言可能只是因为「文件本来就不在」
        assertThat(outside).exists();
    }

    @Test
    @DisplayName("前缀相似的兄弟目录不算「在根目录之下」—— 所以比较用 Path.startsWith 而不是 String")
    void aSiblingWithASharedPrefixIsNotInsideTheRoot() throws Exception {
        LocalImageStore store = new LocalImageStore(tempDir.resolve("data").toString());
        // "data-x" 的字面前缀包含 "data"，String.startsWith 会放它过去
        Path sibling = tempDir.resolve("data-x");
        Files.createDirectories(sibling);
        Files.writeString(sibling.resolve("f.png"), "同事的图");

        assertThatThrownBy(() -> store.read("../data-x/f.png"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("图片不存在");
    }

    @Test
    @DisplayName("引用为空或文件不存在都答 404，而不是 500")
    void missingOrBlankReferencesAreNotFound() {
        LocalImageStore store = new LocalImageStore(tempDir.toString());

        assertThatThrownBy(() -> store.read(null))
                .isInstanceOf(BizException.class).hasMessageContaining("图片引用为空");
        assertThatThrownBy(() -> store.read("  "))
                .isInstanceOf(BizException.class).hasMessageContaining("图片引用为空");
        assertThatThrownBy(() -> store.read("ab/cd/" + "0".repeat(64) + ".png"))
                .isInstanceOf(BizException.class).hasMessageContaining("图片不存在");
    }

    @Test
    @DisplayName("引用指向一个目录时也算「没有这张图」—— 不把目录当文件读")
    void aDirectoryIsNotAnImage() throws Exception {
        LocalImageStore store = new LocalImageStore(tempDir.toString());
        Files.createDirectories(tempDir.resolve("a3"));

        assertThatThrownBy(() -> store.read("a3"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("图片不存在");
    }
}
