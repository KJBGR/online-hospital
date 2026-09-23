package com.onlinehospital.service.drug;

import com.onlinehospital.common.BizException;
import com.onlinehospital.common.ErrorCode;
import com.onlinehospital.domain.entity.Drug;
import com.onlinehospital.domain.entity.DrugInteraction;
import com.onlinehospital.repository.DrugInteractionRepository;
import com.onlinehospital.repository.DrugRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 药品检索与相互作用有向图的读侧。
 *
 * <b>审方那条链不经过这里</b> —— {@code InteractionReviewer} 直接读 repository。
 * 两条链看着像重复，但语义不同：审方链要的是「阻断还是放行」，
 * 这里要的是「给人看的一张图」。合并成一个方法迟早会为了展示需要去改审方口径。
 */
@Service
public class DrugService {

    /** 单页药品条数上限。检索接口是给下拉框用的，一次 100 条已经超出任何人能看完的量。 */
    private static final int MAX_PAGE_SIZE = 100;

    /** 多跳传导的深度上限。见 {@link DrugInteractionRepository#findReachableWithin} 的边界说明。 */
    private static final int MAX_DEPTH = 4;

    private final DrugRepository drugRepository;
    private final DrugInteractionRepository interactionRepository;

    public DrugService(DrugRepository drugRepository,
                       DrugInteractionRepository interactionRepository) {
        this.drugRepository = drugRepository;
        this.interactionRepository = interactionRepository;
    }

    /** 图上的一个节点。带名字是为了让调用方不必再拿 id 回查一遍。 */
    public record GraphNode(Long drugId, String code, String name) {
    }

    /**
     * 有向边。{@code depth} 为 1 表示直接相互作用，大于 1 表示经中间药物传导。
     *
     * 传导路径只是提示，不作为阻断依据（阻断只看直接边）—— 原因写在
     * {@link DrugInteractionRepository#findReachableWithin} 上：多跳的临床证据强度弱得多，
     * 拿它阻断会误伤。返回值里把 depth 带出来，就是为了让前端能把两者分开呈现。
     */
    public record GraphEdge(Long fromDrugId,
                            Long toDrugId,
                            String severity,
                            String mechanism,
                            String description,
                            boolean requiresAction,
                            int depth) {
    }

    /**
     * 一次查图的结果。
     *
     * {@code directEdges} 与 {@code transitivePaths} 分开返回而不是混在一个列表里，
     * 是这条链最重要的一个决定：混起来之后「这三个药能一起吃吗」这个问题就没有答案了 ——
     * 一个经三步传导的提示和一个直接冲突在列表里长得一模一样。
     */
    public record InteractionGraph(List<GraphNode> nodes,
                                   List<GraphEdge> directEdges,
                                   List<GraphEdge> transitivePaths) {
    }

    public Page<Drug> search(String keyword, int page, int size) {
        PageRequest pageable = PageRequest.of(Math.max(page, 0), clampSize(size));
        if (keyword == null || keyword.isBlank()) {
            // 空关键词走 findAll 而不是拼一个 '%%' 的 LIKE：
            // 后者在药品表上等于全表扫描 + 每行三次 LOWER，而结果集完全一样。
            return drugRepository.findAll(pageable);
        }
        return drugRepository.search(keyword.trim(), pageable);
    }

    public Drug require(Long drugId) {
        return drugRepository.findById(drugId)
                .orElseThrow(() -> new BizException(ErrorCode.NOT_FOUND, "药品不存在"));
    }

    /**
     * 单个药品向外的影响面：这个药会影响谁。
     *
     * 方向是「出边」而不是「所有相关边」—— 临床上要回答的是「加这个药之前先看它会碰谁」，
     * 而反方向（谁影响它）在开方时是另一个问题：那张方子里已有的药会不会被它影响，
     * 那是处方级查询（{@link #interactionGraph}）的职责。
     */
    public InteractionGraph interactionsOf(Long drugId) {
        require(drugId);
        List<GraphEdge> edges = interactionRepository.findByFromDrugId(drugId).stream()
                .map(edge -> toEdge(edge, 1))
                .toList();
        return buildGraph(edges, List.of());
    }

    /**
     * 处方级相互作用图。
     *
     * 两次查询分工明确：
     *   - {@code findWithin} 取「两端都在集合内」的边 —— 这是**直接冲突**，也是唯一能阻断处方的依据
     *   - {@code findReachableWithin} 沿边方向走最多 maxDepth 步，只保留 depth ≥ 2 的
     *     落地边作为**传导提示**（depth 1 那批已经被上一条覆盖，重复列出会让图看着比实际严重）
     *
     * @param drugIds 一次处方里的全部药品。少于两个直接返回空图 —— 一味药不可能和自己冲突。
     */
    public InteractionGraph interactionGraph(Collection<Long> drugIds, int maxDepth) {
        Set<Long> ids = drugIds == null ? Set.of() : new LinkedHashSet<>(drugIds);
        if (ids.size() < 2) {
            return new InteractionGraph(List.of(), List.of(), List.of());
        }

        List<GraphEdge> direct = interactionRepository.findWithin(ids).stream()
                .map(edge -> toEdge(edge, 1))
                .toList();

        int depth = Math.min(Math.max(maxDepth, 1), MAX_DEPTH);
        List<GraphEdge> transitive = interactionRepository.findReachableWithin(ids, depth).stream()
                .filter(path -> path.getDepth() != null && path.getDepth() >= 2)
                .map(path -> new GraphEdge(path.getFromDrugId(),
                        path.getToDrugId(),
                        path.getSeverity(),
                        path.getMechanism(),
                        path.getDescription(),
                        Boolean.TRUE.equals(path.getRequiresAction()),
                        path.getDepth()))
                .toList();

        return buildGraph(direct, transitive);
    }

    /**
     * 把边补成图：把所有出现过的药品 id 一次性查出名字。
     *
     * 只发一条 IN 查询，不在循环里逐个 findById —— 传导路径上的中间药物不在入参里，
     * 逐个查会变成典型的 N+1，而这里的 N 由数据决定、不受调用方控制。
     */
    private InteractionGraph buildGraph(List<GraphEdge> direct, List<GraphEdge> transitive) {
        Set<Long> nodeIds = new LinkedHashSet<>();
        for (GraphEdge edge : direct) {
            nodeIds.add(edge.fromDrugId());
            nodeIds.add(edge.toDrugId());
        }
        for (GraphEdge edge : transitive) {
            nodeIds.add(edge.fromDrugId());
            nodeIds.add(edge.toDrugId());
        }

        Map<Long, Drug> drugs = nodeIds.isEmpty()
                ? Map.of()
                : drugRepository.findByIdIn(nodeIds).stream()
                .collect(Collectors.toMap(Drug::getId, Function.identity(), (a, b) -> a));

        List<GraphNode> nodes = new ArrayList<>(nodeIds.size());
        for (Long id : nodeIds) {
            Drug drug = drugs.get(id);
            // 边的两端理论上都是存在的药品（外键约束），但传导查询是原生 SQL，
            // 万一取到一个已下架药品的悬空 id，宁可让节点带 null 名字浮现出来，
            // 也不要静默丢掉 —— 丢掉会让一张有问题的图看起来是干净的。
            nodes.add(new GraphNode(id,
                    drug == null ? null : drug.getCode(),
                    drug == null ? null : drug.getName()));
        }
        return new InteractionGraph(nodes, direct, transitive);
    }

    private static GraphEdge toEdge(DrugInteraction edge, int depth) {
        return new GraphEdge(edge.getFromDrugId(),
                edge.getToDrugId(),
                edge.getSeverity().name(),
                edge.getMechanism(),
                edge.getDescription(),
                Boolean.TRUE.equals(edge.getRequiresAction()),
                depth);
    }

    private static int clampSize(int size) {
        if (size <= 0) {
            return 20;
        }
        return Math.min(size, MAX_PAGE_SIZE);
    }
}
