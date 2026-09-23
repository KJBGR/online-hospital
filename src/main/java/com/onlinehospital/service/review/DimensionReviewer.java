package com.onlinehospital.service.review;

import com.onlinehospital.domain.enums.ReviewDimension;

/**
 * 一个审核维度。
 *
 * 做成接口 + 每个维度一个独立 Bean，而不是一个 service 里的几个私有方法：
 * 本地维度要**并行**跑，而并行单元必须是 Spring 能拿到代理的 Bean，
 * 否则事务、重试、指标这些横切逻辑在并行路径上全部失效
 * （同一个类内部调用绕过代理 —— 本项目在号源回收那里已经栽过一次）。
 *
 * 实现类**不允许抛异常出去**：任何失败都要就地转成
 * {@link ReviewDimensionResult#failed}。理由见 PrescriptionReviewService 的兜底说明。
 */
public interface DimensionReviewer {

    ReviewDimension dimension();

    ReviewDimensionResult review(ReviewContext context);
}
