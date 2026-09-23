package com.onlinehospital.common;

import org.springframework.data.domain.Page;

import java.util.List;

/**
 * 分页响应的信封。
 *
 * <b>不直接返回 Spring 的 {@code Page}。</b> 那个类型会把 {@code Pageable}、{@code Sort}、
 * 甚至 {@code pageable} 内部的偏移量一起序列化出去 —— 那些是仓储层的实现细节，
 * 一旦进了响应体就成了对外契约：内部换个分页实现、字段名变了，客户端就跟着坏。
 * 对外只承诺这五个字段，它们回答的是客户端真正需要的两个问题：这一页有什么、还有多少页。
 *
 * 放在 common 而不是某个控制器里：它被两个以上的控制器用到，放在其中一个里面
 * 会让另一个要么 import 一个与它无关的类，要么复制一份 —— 后者已经开始发生。
 */
public record PageView<T>(List<T> items, int page, int size, long total, int totalPages) {

    /**
     * @param page  分页查询的结果（只读它的元信息）
     * @param items 已经映射成对外视图的条目。**必须与 page 的内容一一对应** ——
     *              这里不做检查：两者不同源时（比如查了 20 条只映射了 10 条）
     *              是调用方的 bug，静默裁剪只会让它更难发现
     */
    public static <T> PageView<T> of(Page<?> page, List<T> items) {
        return new PageView<>(items, page.getNumber(), page.getSize(),
                page.getTotalElements(), page.getTotalPages());
    }
}
