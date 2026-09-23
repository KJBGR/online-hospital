package com.onlinehospital.service.ocr;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * 真画出来的一张图片（不是带魔数的一段字节）。
 *
 * 与 {@link TestImages} 的分工是刻意的：那边造的是**给按字节分派的单测用的替身**
 * （写文件、算 sha、判魔数都不需要真解码）；这边画的是**真图片**，用在三个地方 ——
 * <ul>
 *   <li>集成测试：图片要真的被写成文件、真的算出一个 sha 落进 CHAR(64) 列；</li>
 *   <li>真模型探针（{@link OcrModelProbeTest}）：要断言「模型读出了我画上去的那串字」，
 *       这就必须是一张画了已知文字的图，替身做不到这件事；</li>
 *   <li>两者都要求画出来的东西是**可解码**的 —— {@code ImageIO.write} 真的编了一份 PNG，
 *       而替身里那串魔数交给模型只会得到「这不是一张图」。</li>
 * </ul>
 *
 * 画的是**拉丁字母**：探针要验的是「模型真的看见了这张图」，用中文字形会把
 * 「这个环境画不出这些字」和「模型没认出来」混成同一个失败。
 */
public final class PrescriptionImage {

    private static final int WIDTH = 720;
    private static final int HEIGHT = 420;
    private static final int TEXT_SIZE = 28;
    private static final int FIRST_BASELINE = 80;
    private static final int LINE_HEIGHT = 40;

    private PrescriptionImage() {
    }

    /** 每行一句，逐行往下画。行数超过画布高度时后面的行会被裁掉 —— 调用方自己控制在 8 行内。 */
    public static byte[] withText(String... lines) {
        BufferedImage canvas = new BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = canvas.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, WIDTH, HEIGHT);
            graphics.setColor(Color.BLACK);
            graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, TEXT_SIZE));
            for (int i = 0; i < lines.length; i++) {
                graphics.drawString(lines[i], 32, FIRST_BASELINE + i * LINE_HEIGHT);
            }
        } finally {
            graphics.dispose();
        }
        return encode(canvas);
    }

    private static byte[] encode(BufferedImage image) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (!ImageIO.write(image, "png", out)) {
                throw new IllegalStateException("这个 JRE 里没有 PNG 编码器");
            }
            return out.toByteArray();
        } catch (IOException ex) {
            throw new IllegalStateException("画好的图片编码失败", ex);
        }
    }
}
