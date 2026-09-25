package com.onlinehospital.controller;

import com.onlinehospital.common.Result;
import com.onlinehospital.domain.entity.Department;
import com.onlinehospital.security.RequireRole;
import com.onlinehospital.service.department.DepartmentService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 科室目录。只有读，没有写 —— 科室由 Flyway 迁移维护，
 * 与药品目录同理（见 {@link DrugController} 的类注释）：开放写入口等于给了一条
 * 往挂号依据里注入数据的路。
 *
 * <p>权限是「已登录即可」，与 {@code GET /api/schedules} 保持一致：科室列表本身不是敏感数据，
 * 而它是排班查询的前置（先选科室，再看号）。
 */
@RestController
@RequestMapping("/api/departments")
public class DepartmentController {

    private final DepartmentService departmentService;

    public DepartmentController(DepartmentService departmentService) {
        this.departmentService = departmentService;
    }

    /**
     * 不回 {@code enabled} 字段：这里只返回启用中的科室，那个字段会是个恒为 {@code true} 的常量。
     * 客户端要判的「这个科室能不能挂」由排班接口的余量决定，不由这个字段决定。
     */
    public record DepartmentView(Long id, String code, String name) {

        static DepartmentView of(Department d) {
            return new DepartmentView(d.getId(), d.getCode(), d.getName());
        }
    }

    @GetMapping
    @RequireRole
    public Result<List<DepartmentView>> list() {
        return Result.ok(departmentService.listEnabled().stream()
                .map(DepartmentView::of)
                .toList());
    }
}
