<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import type { FormInstance, FormRules } from 'element-plus'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
const route = useRoute()
const router = useRouter()

const formRef = ref<FormInstance>()
const loading = ref(false)

const form = reactive({
  username: '',
  password: '',
})

const rules: FormRules = {
  username: [{ required: true, message: '请输入用户名', trigger: 'blur' }],
  password: [{ required: true, message: '请输入口令', trigger: 'blur' }],
}

/**
 * 种子账号。它们来自 V3/V5 迁移脚本，不是密钥 —— README 里也是公开写着的。
 * 放进界面是为了演示时不用翻文档：一个按钮就能切到另一个角色，
 * 而这条主线的重点恰恰是「不同角色看到的状态不一样」。
 */
const demoAccounts = [
  { role: '患者', username: 'patient1', password: 'Patient@123' },
  { role: '医生', username: 'doctor1', password: 'Doctor@123' },
  { role: '药师', username: 'pharmacist', password: 'Pharma@123' },
  { role: '管理员', username: 'admin', password: 'Admin@123' },
]

function fill(account: { username: string; password: string }): void {
  form.username = account.username
  form.password = account.password
}

async function submit(): Promise<void> {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  loading.value = true
  try {
    await auth.login(form.username, form.password)
    // 401、429 的提示都由 axios 拦截器统一发了，这里不再重复提示，
    // 只负责在成功时把人送到他本来想去的地方。
    const redirect = route.query.redirect
    await router.push(typeof redirect === 'string' ? redirect : auth.homePath)
  } catch {
    // 已由拦截器提示
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <el-card class="login-card">
      <h1 class="login-title">互联网医院 · AI 智能诊疗平台</h1>
      <p class="muted login-sub">挂号 → 问诊 → 开方 → 审方 → 发药</p>

      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-position="top"
        @keyup.enter="submit"
      >
        <el-form-item label="用户名" prop="username">
          <el-input v-model="form.username" placeholder="用户名" autocomplete="username" />
        </el-form-item>
        <el-form-item label="口令" prop="password">
          <el-input
            v-model="form.password"
            type="password"
            placeholder="口令"
            show-password
            autocomplete="current-password"
          />
        </el-form-item>
        <el-button type="primary" class="login-submit" :loading="loading" @click="submit">
          登录
        </el-button>
      </el-form>

      <el-divider>演示账号</el-divider>
      <div class="demo-accounts">
        <el-button
          v-for="account in demoAccounts"
          :key="account.username"
          size="small"
          @click="fill(account)"
        >
          {{ account.role }} {{ account.username }}
        </el-button>
      </div>

      <el-alert
        class="login-note"
        type="info"
        :closable="false"
        show-icon
        title="登录状态在服务端不持久"
        description="令牌是自签的 HMAC 串，密钥为随机生成 —— 后端一重启，所有已发出的令牌立即失效，需要重新登录。"
      />
    </el-card>
  </div>
</template>

<style scoped>
.login-page {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 100%;
  padding: 24px;
}

.login-card {
  width: 420px;
}

.login-title {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
  text-align: center;
}

.login-sub {
  margin: 8px 0 24px;
  text-align: center;
}

.login-submit {
  width: 100%;
}

.demo-accounts {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.login-note {
  margin-top: 20px;
}
</style>
