<script setup lang="ts">
import { computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { ROLE_LABEL, TITLE_LABEL } from '@/utils/labels'
import NotificationBell from '@/components/NotificationBell.vue'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

/** 未登录时（登录页、404）不套框架布局 —— 顶栏上的「退出」和菜单都是空的，只会碍事。 */
const showLayout = computed(() => auth.isLoggedIn && route.name !== 'login')

const subtitle = computed(() => {
  const profile = auth.profile
  if (!profile) return ''
  const parts = [ROLE_LABEL[profile.role]]
  if (profile.title) parts.push(TITLE_LABEL[profile.title])
  return parts.join(' · ')
})

function logout(): void {
  auth.logout()
  void router.push('/login')
}
</script>

<template>
  <router-view v-if="!showLayout" />

  <el-container v-else class="layout">
    <el-header class="topbar">
      <span class="brand">互联网医院 · AI 智能诊疗平台</span>
      <div class="topbar-right">
        <notification-bell />
        <span class="muted">{{ auth.displayName }}（{{ subtitle }}）</span>
        <el-button link type="primary" @click="logout">退出</el-button>
      </div>
    </el-header>

    <el-container>
      <el-aside width="180px" class="sidebar">
        <!-- router 属性让菜单项直接当链接用，省得每项自己绑 click -->
        <el-menu :default-active="route.path" router>
          <el-menu-item v-for="item in auth.menus" :key="item.path" :index="item.path">
            {{ item.label }}
          </el-menu-item>
        </el-menu>
      </el-aside>

      <el-main class="main">
        <router-view />
      </el-main>
    </el-container>
  </el-container>
</template>

<style scoped>
.layout {
  height: 100%;
}

.topbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  background: #fff;
  border-bottom: 1px solid #e4e7ed;
}

.brand {
  font-size: 16px;
  font-weight: 600;
}

.topbar-right {
  display: flex;
  align-items: center;
  gap: 16px;
}

.sidebar {
  background: #fff;
  border-right: 1px solid #e4e7ed;
}

.main {
  background: #f5f7fa;
}
</style>
