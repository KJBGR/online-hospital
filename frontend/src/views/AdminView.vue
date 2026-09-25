<script setup lang="ts">
/**
 * 管理员首页。
 *
 * 管理员名下有 8 个后端接口（排班发布、死信重投、路由表、号源总览），
 * 但**这个前端没有做运维页** —— 它们是给运维用的，不是这条主线要演示的东西。
 * 与其造一堆半成品的表格，不如把这件事写清楚。
 */
const adminOnlyApis = [
  { method: 'POST', path: '/api/schedules', note: '发布/调整排班（幂等 upsert：同一医生+日期+时段是改写，不是新建）' },
  { method: 'GET', path: '/api/dead-letters', note: '死信列表 —— Kafka 重试耗尽后归档下来的消息' },
  { method: 'POST', path: '/api/dead-letters/{id}/replay', note: '重投死信' },
  { method: 'GET', path: '/api/consultations/{id}/verify', note: '对账：把投影与「从事件流重算一遍」的结果比一比' },
]
</script>

<template>
  <div class="page">
    <h2 class="page-title">管理员概览</h2>

    <el-alert
      type="info"
      :closable="false"
      show-icon
      title="运维页面不在本前端的范围内"
      description="下面这些接口都存在且可用（可以用 curl 或 Knife4j 直接调），但没有对应的界面 —— 这个前端的目标是把患者主线跑通，不是把 41 条路由都做成一页。"
    />

    <el-table :data="adminOnlyApis" class="card-gap" style="margin-top: 16px">
      <el-table-column prop="method" label="方法" width="90" />
      <el-table-column prop="path" label="路径" width="320" />
      <el-table-column prop="note" label="说明" />
    </el-table>
  </div>
</template>
