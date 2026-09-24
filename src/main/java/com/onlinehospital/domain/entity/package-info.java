/**
 * 实体。表结构一律由 {@code db/migration} 下的手写迁移定义，
 * JPA 只做校验（{@code ddl-auto: validate}）—— 所以**下面的约定不是风格问题，是正确性问题**。
 *
 * <h2>DB 生成的时间列必须配 {@code @Generated}</h2>
 *
 * 本包所有实体都有 {@code created_at} / {@code updated_at}（部分还有 {@code occurred_at} /
 * {@code consumed_at}），它们的值是数据库填的：
 * <pre>
 *   created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 *   updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
 * </pre>
 * 映射上写 {@code insertable = false, updatable = false}（不在 INSERT/UPDATE 里写它们，
 * 让 DB 当唯一的时间来源），**但只有这两个属性是不够的** —— Hibernate 不会因此回读，
 * 刚插入的实体里这两个字段仍是 {@code null}。
 *
 * <p>表现：创建类接口的响应里 {@code createdAt} 恒为 {@code null}，而紧接着
 * {@code GET} 同一个资源又有值。前端拿到的「创建时间」是空的，
 * 而库里其实好好的 —— 一个只在写入路径上出现、且不报错的错误。
 *
 * <p>所以每个这样的字段都要加上对应的事件：
 * <pre>
 *   &#64;Generated(event = EventType.INSERT)                    // created_at / occurred_at / consumed_at
 *   &#64;Generated(event = {EventType.INSERT, EventType.UPDATE}) // updated_at
 * </pre>
 *
 * <p>2026-09-24 起真服务、走 HTTP 跑完整闭环时才发现：17 个实体全都有这个问题。
 * 有 {@code EntityTimestampHydrationTest} 盯着这条约定 —— 新加实体时忘了加 {@code @Generated}
 * 会红，而不是等到前端某天发现时间是空的。
 */
package com.onlinehospital.domain.entity;
