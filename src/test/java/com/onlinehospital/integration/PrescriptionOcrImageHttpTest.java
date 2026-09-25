package com.onlinehospital.integration;

import com.onlinehospital.service.ocr.ImageFormat;
import com.onlinehospital.service.ocr.LocalImageStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code GET /api/prescriptions/ocr/{id}/image} —— 全仓唯一一个不返回 {@code Result} 的接口。
 *
 * <h2>为什么要专门为它写一条走 HTTP 的测试</h2>
 *
 * 它是唯一一个返回**二进制 + 响应头**的接口，而这两样东西在 service 层是看不见的：
 * {@code Content-Type} 由谁填、{@code Cache-Control} 有没有、缺文件时框架把它映射成
 * 几号状态码 —— 全部发生在路由与序列化这一层。{@link PrescriptionOcrService#findImage}
 * 的正确性（路径穿越、按内容嗅探）可以由别处保证，但「这个 URL 到底回了什么」只有这里能答。
 *
 * <h2>断言里最要紧的两条</h2>
 *
 * <ul>
 *   <li><b>{@code Content-Type} 按内容判，不按 {@code image_ref} 的后缀判。</b>
 *       下面的用例刻意把 JPEG 的字节写进一个 {@code .png} 的文件名里 ——
 *       存储目录里出现不是本应用写进去的东西时，该听的是字节。</li>
 *   <li><b>{@code Cache-Control} 必须是 {@code private}。</b>URL 里只有一个自增 id，
 *       任何共享缓存按 URL 缓存之后，A 患者的处方照片会被发给 B 患者。
 *       这一条不是性能配置，是隐私边界。</li>
 * </ul>
 */
@EnabledIf("mysqlReachable")
class PrescriptionOcrImageHttpTest extends DevInfraHttpSupport {

    /** 静态初始化而不是 {@code @TempDir}：{@code @DynamicPropertySource} 要在这个值拿得到的时候跑。 */
    private static final Path STORAGE_DIR = createStorageDir();

    private static final AtomicLong SEQ = new AtomicLong(System.nanoTime() % 100_000_000L);

    private static final byte[] PNG = png();
    private static final byte[] JPEG = jpeg();

    @DynamicPropertySource
    static void pointAtTheStorageDirectory(DynamicPropertyRegistry registry) {
        registry.add("app.ocr.storage-dir", STORAGE_DIR::toString);
    }

    @Autowired
    private LocalImageStore imageStore;

    private String token;
    private long patientId;

    @BeforeEach
    void registerAPatient() throws Exception {
        String username = "ocr-img" + SEQ.incrementAndGet();
        MvcResult result = mockMvc.perform(jsonPost("/api/auth/register", """
                {"username":"%s","password":"Passw0rd!","realName":"回读测试","phone":"%s"}
                """.formatted(username, freshPhone()))).andReturn();
        token = json(result).path("data").path("token").asText();
        patientId = json(result).path("data").path("profile").path("userId").asLong();
        registeredUsername = username;
    }

    private String registeredUsername;

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update("DELETE FROM prescription_ocr WHERE patient_id IN (?, ?)", patientId, patientId + 1);
        if (registeredUsername != null) {
            jdbcTemplate.update("DELETE FROM sys_user WHERE username = ?", registeredUsername);
            registeredUsername = null;
        }
    }

    @Test
    @DisplayName("原图回读：200 + 按内容嗅探的 Content-Type + 一模一样地字节 + private 缓存")
    void theStoredImageComesBackOverHttp() throws Exception {
        Long id = storeRow(PNG, ImageFormat.PNG);

        MvcResult result = mockMvc.perform(authed(get("/api/prescriptions/ocr/{id}/image", id), token))
                .andExpect(status().isOk())
                .andReturn();

        assertThat(result.getResponse().getContentType()).isEqualTo("image/png");
        assertThat(result.getResponse().getHeader("Cache-Control"))
                .as("必须是 private —— 共享缓存按 URL 缓存会把 A 患者的处方照片发给 B 患者")
                .isEqualTo("private, max-age=3600");
        assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(PNG);
    }

    @Test
    @DisplayName("Content-Type 听字节的，不听 image_ref 的后缀 —— 两者不一致时以内容为准")
    void theMediaTypeFollowsTheContentNotTheReference() throws Exception {
        // 把 JPEG 的字节写到 sha.png 这个路径下，模拟「存储目录里混进了不是本应用写的东西」
        String sha = "a".repeat(64);
        Path target = STORAGE_DIR.resolve(sha.substring(0, 2)).resolve(sha.substring(2, 4))
                .resolve(sha + ".png");
        Files.createDirectories(target.getParent());
        Files.write(target, JPEG);
        Long id = insertRowFor(patientId,
                sha.substring(0, 2) + "/" + sha.substring(2, 4) + "/" + sha + ".png", sha);

        MvcResult result = mockMvc.perform(authed(get("/api/prescriptions/ocr/{id}/image", id), token))
                .andExpect(status().isOk())
                .andReturn();

        assertThat(result.getResponse().getContentType())
                .as("后缀是写入那一刻的结论，字节才是此刻一直成立的事实")
                .isEqualTo("image/jpeg");
    }

    @Test
    @DisplayName("记录不存在、文件不在、不属于本人 —— 三种都是 404，不泄漏「它存在但你看不到」")
    void everyKindOfAbsenceIsANotFound() throws Exception {
        Long id = storeRow(PNG, ImageFormat.PNG);

        // ① 记录不存在
        mockMvc.perform(authed(get("/api/prescriptions/ocr/{id}/image", id + 999_999L), token))
                .andExpect(status().isNotFound());

        // ② 记录在，但文件被删了（内容寻址的已知代价：删记录不会删文件，反过来也一样）
        Files.delete(STORAGE_DIR.resolve(imageRefOf(id)));
        mockMvc.perform(authed(get("/api/prescriptions/ocr/{id}/image", id), token))
                .andExpect(status().isNotFound());   // 404 而不是 500

        // ③ 别人的记录
        Long other = insertRowFor(patientId + 1, "ab/cd/" + "b".repeat(64) + ".png", "b".repeat(64));
        mockMvc.perform(authed(get("/api/prescriptions/ocr/{id}/image", other), token))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("没带令牌：401 —— 这个端点的权限与元数据接口完全一致，不因为是「只是张图」而放宽")
    void withoutATokenItIsUnauthorized() throws Exception {
        Long id = storeRow(PNG, ImageFormat.PNG);

        mockMvc.perform(get("/api/prescriptions/ocr/{id}/image", id))
                .andExpect(status().isUnauthorized());
    }

    // ------------------------------------------------------------------ 造数据

    /** 真的写一份文件，再插一条指向它的记录。返回记录 id。 */
    private Long storeRow(byte[] bytes, ImageFormat format) throws IOException {
        String sha = sha256(bytes);
        String ref = imageStore.store(bytes, sha, format);
        return insertRowFor(patientId, ref, sha);
    }

    /**
     * 插一条 {@code prescription_ocr}。这里直接用 JdbcTemplate 而不是仓库/服务：
     * 要测的是**读**路径，写路径有自己的测试，而从上传接口造数据会顺带依赖模型替身。
     */
    private Long insertRowFor(Long ownerId, String ref, String sha) {
        jdbcTemplate.update("""
                INSERT INTO prescription_ocr (consultation_id, patient_id, image_ref, image_sha256, status)
                VALUES (NULL, ?, ?, ?, 'SUCCEEDED')
                """, ownerId, ref, sha);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM prescription_ocr WHERE patient_id = ? ORDER BY id DESC LIMIT 1",
                Long.class, ownerId);
    }

    /** 从记录里取回 {@code image_ref}，用于按路径删文件。 */
    private String imageRefOf(Long id) {
        return jdbcTemplate.queryForObject(
                "SELECT image_ref FROM prescription_ocr WHERE id = ?", String.class, id);
    }

    // ------------------------------------------------------------------ 字节工具

    private static String sha256(byte[] bytes) throws IOException {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            return java.util.HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IOException(ex);
        }
    }

    /** 带正确魔数的一段字节。这一层的代码按魔数分派，没有一处需要真的解码。 */
    private static byte[] png() {
        byte[] magic = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
        return Arrays.copyOf(magic, 64);
    }

    private static byte[] jpeg() {
        byte[] magic = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
        return Arrays.copyOf(magic, 32);
    }

    private static Path createStorageDir() {
        try {
            return Files.createTempDirectory("oh-ocr-image-http");
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
