<script setup lang="ts">
import { useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
const router = useRouter()
</script>

<template>
  <el-result icon="warning" title="页面不存在" sub-title="这个地址没有对应的页面">
    <template #extra>
      <el-button type="primary" @click="router.push(auth.isLoggedIn ? auth.homePath : '/login')">
        回到首页
      </el-button>
    </template>
  </el-result>
</template>
