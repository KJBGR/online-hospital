package com.onlinehospital.service.department;

import com.onlinehospital.domain.entity.Department;
import com.onlinehospital.repository.DepartmentRepository;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 科室目录的读侧。
 *
 * <p>存在的理由是补上一个**调用链上的断点**：{@code GET /api/schedules} 的
 * {@code departmentId} 是必填参数，而在本类出现之前，全仓没有任何接口能告诉客户端
 * 「有哪些科室、它们的 id 分别是几」。患者端因此无法迈出选科室这一步。
 *
 * <p><b>为什么不能在客户端写死科室 id</b>：{@code department} 表的种子数据
 * （Flyway V3）是 {@code INSERT INTO department (code, name, enabled)}，**不含 id** ——
 * id 由自增分配，同一个 code 在不同库里的 id 可以不同（本机开发库就不是从 1 开始的）。
 * 前端写死 id 的代码在换一个库之后会静默指向别的科室，而不是报错。
 *
 * <p>只回 {@code enabled = true} 的科室：停用的科室不应该还能被挂到号。
 * 这与 {@link DepartmentRepository#findByEnabledTrueOrderByIdAsc()} 的语义一致 ——
 * 该方法在本类出现之前没有调用方。
 */
@Service
public class DepartmentService {

    private final DepartmentRepository departmentRepository;

    public DepartmentService(DepartmentRepository departmentRepository) {
        this.departmentRepository = departmentRepository;
    }

    /** 按 id 升序。顺序稳定，客户端的下拉框不会每次刷新都重排。 */
    public List<Department> listEnabled() {
        return departmentRepository.findByEnabledTrueOrderByIdAsc();
    }
}
