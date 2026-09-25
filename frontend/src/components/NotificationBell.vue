<script setup lang="ts">
/**
 * 顶栏的未读角标。
 *
 * 通知是 Kafka 异步写库的，没有任何推送通道（后端没有 WebSocket / SSE），
 * 所以这里只能轮询。30 秒一次是刻意的取舍：角标晚半分钟不准没有代价，
 * 而更密的轮询会在每个打开的标签页上持续打后端。
 *
 * 拉取失败时**不提示**：角标是装饰性的，为它弹一个错误框会盖掉用户正在做的事。
 * 真正的失败在通知页里会显式报出来。
 */
import { onMounted, onUnmounted, ref } from 'vue'
import { unreadCount } from '@/api/notification'

const count = ref(0)
let timer: number | undefined

async function refresh(): Promise<void> {
  try {
    count.value = (await unreadCount()).count
  } catch {
    // 见上：角标失败静默
  }
}

onMounted(() => {
  void refresh()
  timer = window.setInterval(() => void refresh(), 30_000)
})

onUnmounted(() => {
  if (timer !== undefined) window.clearInterval(timer)
})
</script>

<template>
  <router-link to="/notifications" class="bell">
    <el-badge :value="count" :hidden="count === 0" :max="99">
      <span class="bell-text">通知</span>
    </el-badge>
  </router-link>
</template>

<style scoped>
.bell {
  display: inline-flex;
  align-items: center;
  color: #606266;
}

.bell-text {
  padding: 0 4px;
}
</style>
