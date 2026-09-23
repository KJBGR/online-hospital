package com.onlinehospital.service.ocr;

/**
 * 模型这次的输出我们用不了 —— 结构不对，或者该给判断的地方它没给。
 *
 * <b>为什么不直接抛 {@code IllegalArgumentException}。</b> 那样调用方只能
 * {@code catch (IllegalArgumentException)}，而那个类型同样会被我们自己代码里的参数
 * 校验错误抛出来。捕获它等于把「模型输出坏了」和「我们写错了」混成一条处理路径 ——
 * 前者该记成一次 FAILED 识别并让人重拍，后者该炸在开发期。
 *
 * <b>为什么不复用 {@code LlmUnavailableException}。</b> 那个异常的含义是「模型服务不可用」
 * （超时、401、连不上），它的 {@code retryable()} 会让上层考虑重投。这里的情况恰好相反：
 * 服务是通的，是它这一次答的东西不能要 —— 重投同样的问题多半得到同样的形状，
 * 该做的是把原始输出原样记下来给人看。
 *
 * 包内可见：只有 {@link OcrExtraction} 抛它、只有 {@link PrescriptionOcrService} 接它。
 */
class OcrUnusableException extends RuntimeException {

    OcrUnusableException(String message) {
        super(message);
    }
}
