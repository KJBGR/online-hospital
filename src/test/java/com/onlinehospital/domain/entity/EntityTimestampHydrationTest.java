package com.onlinehospital.domain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import org.hibernate.annotations.Generated;
import org.hibernate.generator.EventType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 反射守卫：每个「由数据库填值」的时间列都必须带 {@code @Generated}。
 *
 * <h2>守的是什么</h2>
 *
 * 本包所有实体的 {@code created_at} / {@code updated_at}（部分还有 {@code occurred_at} /
 * {@code consumed_at}）都由 DB 的 {@code DEFAULT CURRENT_TIMESTAMP(3)} 填，映射上写着
 * {@code insertable = false} —— Hibernate 因此不在 INSERT 里写它们，但<b>也不会回读</b>：
 * 刚插入的实体里这几个字段仍是 {@code null}。
 *
 * <p>症状是「创建类接口的响应里 {@code createdAt} 恒为 null，而紧接着 GET 同一个资源又有值」。
 * 2026-09-24 起真服务走 HTTP 才发现，<b>17 个实体无一例外</b> —— 也就是说这是一个
 * 「写的人不知道、读的人不报错、库里的值完全正确」的错误。
 *
 * <p>它不是靠人记得加注解能防住的：新加一个实体、从别的实体复制粘贴过来，
 * 忘了那两行 {@code @Generated} 什么都不会发生。<b>所以由这个测试来记。</b>
 *
 * <p>约定写在 {@code package-info.java} 里，这里只是它的执行者。
 */
class EntityTimestampHydrationTest {

    /**
     * 扫的是 production classpath 上带 {@code @Entity} 的类，而不是写死一张类名清单 ——
     * 写死清单意味着「新加实体时守卫默认不管它」，那正好是它要防的场景。
     */
    private static final String ENTITY_PACKAGE = "com.onlinehospital.domain.entity";

    /** 2026-09-24 的实测值：17 个实体、22 个 insertable=false 的时间列。作为下限，不是冻结值。 */
    private static final int KNOWN_ENTITIES = 17;
    private static final int KNOWN_GENERATED_COLUMNS = 22;

    @Test
    @DisplayName("每个 insertable=false 的时间列都带 @Generated，且事件类型与列语义一致")
    void everyDatabaseGeneratedColumnIsMarkedGenerated() {
        List<Class<?>> entities = entityClasses();
        assertThat(entities.size())
                .as("扫到的实体太少（%d）。注解被改名、包被搬走、或扫描本身失效，"
                        + "都会让这条守卫变成「空转」——那比没有守卫更糟，因为它会绿",
                        entities.size())
                .isGreaterThanOrEqualTo(KNOWN_ENTITIES);

        List<String> missing = new ArrayList<>();
        List<String> wrongEvents = new ArrayList<>();
        int checked = 0;

        for (Class<?> entity : entities) {
            for (Field field : fieldsOf(entity)) {
                Column column = field.getAnnotation(Column.class);
                if (column == null || column.insertable()) {
                    continue;
                }

                checked++;
                String where = entity.getSimpleName() + "." + field.getName()
                        + "（列 " + columnName(column, field) + "）";

                Generated generated = field.getAnnotation(Generated.class);
                if (generated == null) {
                    missing.add(where);
                    continue;
                }

                Set<EventType> events = generated.event().length == 0
                        ? EnumSet.noneOf(EventType.class)
                        : EnumSet.copyOf(List.of(generated.event()));

                // INSERT 一律要有：这些列的值第一次出现就是在插入时。
                // UPDATE 只在 updated_at 上要有 —— 它由 ON UPDATE CURRENT_TIMESTAMP(3)
                // 在每次更新时重写；其余几列加了 UPDATE 反而会让更新时读到本来不该动的值。
                boolean wantsUpdate = columnName(column, field).endsWith("updated_at");
                if (!events.contains(EventType.INSERT) || wantsUpdate != events.contains(EventType.UPDATE)) {
                    wrongEvents.add(where + " 事件=" + events
                            + (wantsUpdate ? "（updated_at 需要 {INSERT, UPDATE}）" : "（其余列只要 {INSERT}）"));
                }
            }
        }

        assertThat(checked)
                .as("带 insertable=false 的时间列只有 %d 个，少于已知的 %d 个 —— "
                        + "要么列被删了，要么 @Column 的写法变了导致这里认不出来",
                        checked, KNOWN_GENERATED_COLUMNS)
                .isGreaterThanOrEqualTo(KNOWN_GENERATED_COLUMNS);

        assertThat(missing)
                .as("这些列由数据库填值，但缺 @Generated —— 插入后的实体里它们还是 null，"
                        + "于是创建类接口的响应里这个字段是空的（而库里其实好好的）")
                .isEmpty();
        assertThat(wrongEvents)
                .as("@Generated 的事件类型与列的语义对不上")
                .isEmpty();
    }

    // ------------------------------------------------------------------ helpers

    private static List<Class<?>> entityClasses() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Entity.class));

        List<Class<?>> classes = new ArrayList<>();
        for (BeanDefinition definition : scanner.findCandidateComponents(ENTITY_PACKAGE)) {
            try {
                classes.add(Class.forName(definition.getBeanClassName()));
            } catch (ClassNotFoundException ex) {
                throw new IllegalStateException("@Entity 扫到了却加载不了：" + definition.getBeanClassName(), ex);
            }
        }
        return classes;
    }

    /** 声明在实体自身或任一父类上的字段。JPA 允许把时间列放在 {@code @MappedSuperclass} 里。 */
    private static List<Field> fieldsOf(Class<?> entity) {
        List<Field> fields = new ArrayList<>();
        for (Class<?> current = entity; current != null && current != Object.class;
                current = current.getSuperclass()) {
            fields.addAll(List.of(current.getDeclaredFields()));
        }
        return fields;
    }

    /** {@code @Column} 没写 {@code name} 时，列名由字段名按 JPA 的命名策略推出。 */
    private static String columnName(Column column, Field field) {
        return column.name().isEmpty() ? field.getName() : column.name();
    }
}
