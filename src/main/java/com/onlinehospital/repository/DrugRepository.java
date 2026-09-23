package com.onlinehospital.repository;

import com.onlinehospital.domain.entity.Drug;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface DrugRepository extends JpaRepository<Drug, Long> {

    Optional<Drug> findByCode(String code);

    List<Drug> findByIdIn(Collection<Long> ids);

    /**
     * 药品检索：商品名、通用名、编码三处模糊匹配。
     *
     * 三处都查是因为医生脑子里装的是商品名（「波立维」），药师拿着的是通用名（「氯吡格雷」），
     * 而系统间对接用的是编码。只做一个字段的检索会让其中一类使用者查不到药，
     * 然后他们就会开始按 id 猜 —— 这在开方场景里是真的会开错药的。
     *
     * 不含 contraindications 的 JSON 内检索：那是审方用的结构化数据，
     * 拿它做全文匹配会把「含阿司匹林成分」和「阿司匹林」混成一类。
     */
    @Query("""
            SELECT d FROM Drug d
             WHERE LOWER(d.name) LIKE LOWER(CONCAT('%', :keyword, '%'))
                OR LOWER(d.genericName) LIKE LOWER(CONCAT('%', :keyword, '%'))
                OR LOWER(d.code) LIKE LOWER(CONCAT('%', :keyword, '%'))
            """)
    Page<Drug> search(@Param("keyword") String keyword, Pageable pageable);

    /**
     * 精确同名匹配：商品名或通用名与给定名字**完全相同**（忽略大小写）。
     *
     * <b>不用 {@link #search} 代替。</b> 那是 LIKE 模糊匹配，拿它做自动对码会把
     * 「阿司匹林」对到「阿司匹林肠溶片」「阿司匹林维C片」上 —— 在开方流程里差一个剂型
     * 就是差一个药，而这个差异在界面上只表现为一个高亮的匹配结果。
     * 处方 OCR 的场景是「把看到的字对上库里的药」，能精确对上就对上，
     * 对不上就交给人选（{@link #search} 的结果作为候选给人看），不猜。
     *
     * 返回 List 而不是 Optional：商品名与通用名分属两条记录时会出现两个命中，
     * 那是「无法自动判定」，必须让调用方看得见这个歧义，而不是悄悄取第一个。
     */
    @Query("""
            SELECT d FROM Drug d
             WHERE LOWER(d.name) = LOWER(:name)
                OR LOWER(d.genericName) = LOWER(:name)
            """)
    List<Drug> matchExactName(@Param("name") String name);
}
