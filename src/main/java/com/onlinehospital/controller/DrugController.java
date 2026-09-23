package com.onlinehospital.controller;

import com.onlinehospital.common.PageView;
import com.onlinehospital.common.Result;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.security.RateLimit;
import com.onlinehospital.security.RequireRole;
import com.onlinehospital.service.drug.DrugService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.data.domain.Page;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;

/**
 * 药品检索与相互作用有向图的读接口。
 *
 * 全部只要求「已登录」：药品目录不是敏感数据，而医生开方、药师审方、
 * 患者看自己吃了什么药都要读它。这里没有任何写入口 —— 药品表由离线数据维护，
 * 开放写接口等于给了一条往审方依据里注入假数据的路。
 */
@RestController
@RequestMapping("/api/drugs")
public class DrugController {

    private final DrugService drugService;

    public DrugController(DrugService drugService) {
        this.drugService = drugService;
    }

    public record DrugView(Long id,
                           String code,
                           String name,
                           String genericName,
                           String category,
                           String spec,
                           BigDecimal maxDailyDose,
                           String doseUnit,
                           Boolean rxOnly) {

        static DrugView of(Drug d) {
            return new DrugView(d.getId(),
                    d.getCode(),
                    d.getName(),
                    d.getGenericName(),
                    d.getCategory(),
                    d.getSpec(),
                    d.getMaxDailyDose(),
                    d.getDoseUnit(),
                    d.getRxOnly());
        }
    }

    public record InteractionGraphRequest(@NotEmpty List<Long> drugIds, Integer maxDepth) {
    }

    /**
     * 药品检索。{@code keyword} 为空时返回全部（分页）——
     * 下拉框首次聚焦时需要一个初始列表，让客户端为此再写一个「无条件查询」的接口是多余的。
     */
    @GetMapping
    @RequireRole
    public Result<PageView<DrugView>> search(@RequestParam(required = false) String keyword,
                                             @RequestParam(defaultValue = "0") int page,
                                             @RequestParam(defaultValue = "20") int size) {
        Page<Drug> result = drugService.search(keyword, page, size);
        return Result.ok(PageView.of(result, result.getContent().stream().map(DrugView::of).toList()));
    }

    @GetMapping("/{id}")
    @RequireRole
    public Result<DrugView> detail(@PathVariable Long id) {
        return Result.ok(DrugView.of(drugService.require(id)));
    }

    /** 单药向外的影响面（出边）。 */
    @GetMapping("/{id}/interactions")
    @RequireRole
    public Result<DrugService.InteractionGraph> interactions(@PathVariable Long id) {
        return Result.ok(drugService.interactionsOf(id));
    }

    /**
     * 处方级相互作用图。
     *
     * POST 而不是 GET + 逗号分隔的 id 列表：一次处方可能有十几味药，
     * 塞进 URL 会撞上长度限制，而那种失败在客户端表现为「偶发 414」——
     * 只有药开得多的时候才复现，最难查的一类问题。
     */
    @PostMapping("/interaction-graph")
    @RequireRole
    @RateLimit(usage = "drug:graph", capacity = 20, refillPerSecond = 5)
    public Result<DrugService.InteractionGraph> interactionGraph(
            @Valid @RequestBody InteractionGraphRequest request) {
        int maxDepth = request.maxDepth() == null ? 2 : request.maxDepth();
        return Result.ok(drugService.interactionGraph(request.drugIds(), maxDepth));
    }
}
