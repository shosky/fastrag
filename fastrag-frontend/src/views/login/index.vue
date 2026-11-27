<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { useUserStore } from '@/stores/user'
import { useSystemStore } from '@/stores/system'
import { ElMessage } from 'element-plus'
import type { FormInstance, FormRules } from 'element-plus'

const REMEMBER_KEY = 'fastrag:login:username'

const router = useRouter()
const userStore = useUserStore()
const systemStore = useSystemStore()
const formRef = ref<FormInstance>()
const loading = ref(false)
const rememberMe = ref(false)

const loginForm = reactive({
  username: 'admin',
  password: 'admin123',
})

const rules: FormRules = {
  username: [{ required: true, message: '请输入账号或邮箱', trigger: 'blur' }],
  password: [{ required: true, message: '请输入密码', trigger: 'blur' }],
}

onMounted(async () => {
  const saved = localStorage.getItem(REMEMBER_KEY)
  if (saved) {
    loginForm.username = saved
    rememberMe.value = true
  }
  try {
    await systemStore.loadConfig()
  } catch { /* 登录页加载系统配置是可选的，静默失败 */ }
})

async function handleLogin() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  loading.value = true
  try {
    const success = await userStore.login(loginForm.username, loginForm.password)
    if (success) {
      if (rememberMe.value) {
        localStorage.setItem(REMEMBER_KEY, loginForm.username)
      } else {
        localStorage.removeItem(REMEMBER_KEY)
      }
      ElMessage.success('登录成功')
      router.push('/home')
    } else {
      ElMessage.error('登录失败')
    }
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <!-- ==================== 背景：浅蓝渐变 + 波浪 ==================== -->
    <div class="login-bg" aria-hidden="true">
      <div class="login-bg__wave login-bg__wave--1" />
      <div class="login-bg__wave login-bg__wave--2" />
      <div class="login-bg__wave login-bg__wave--3" />
      <div class="login-bg__wave login-bg__wave--4" />
      <div class="login-bg__glow" />
    </div>

    <!-- ==================== 顶部品牌栏 ==================== -->
    <header class="login-topbar">
      <router-link to="/portal" class="login-topbar__brand">
        <span class="login-topbar__logo">AIS</span>
        <span class="login-topbar__divider" />
        <span class="login-topbar__name">{{ systemStore.systemName }}</span>
      </router-link>
    </header>

    <!-- ==================== 中央 3D 玻璃方块装饰 ==================== -->
    <div class="login-art" aria-hidden="true">
      <div class="login-art__orbit login-art__orbit--1" />
      <div class="login-art__orbit login-art__orbit--2" />
      <div class="login-art__glow" />
      <div class="login-art__layer login-art__layer--1" />
      <div class="login-art__layer login-art__layer--2" />
      <div class="login-art__layer login-art__layer--3" />
      <div class="login-art__cube-wrap">
        <div class="login-art__cube">
          <div class="login-art__face login-art__face--top" />
          <div class="login-art__face login-art__face--front" />
          <div class="login-art__face login-art__face--right" />
        </div>
      </div>
      <span class="login-art__dot login-art__dot--1" />
      <span class="login-art__dot login-art__dot--2" />
      <span class="login-art__dot login-art__dot--3" />
    </div>

    <!-- ==================== 主体 ==================== -->
    <main class="login-main">
      <!-- 左侧品牌区 -->
      <section class="login-hero">
        <h1 class="login-hero__title">
          连接知识，<br>释放 <span class="login-hero__ai">AI</span> 的无限可能
        </h1>
        <p class="login-hero__desc">企业级知识管理<i>·</i>智能检索增强<i>·</i>知识图谱驱动</p>
        <ul class="login-hero__features">
          <li>
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
              <polygon points="12 3 2.5 7.5 12 12 21.5 7.5 12 3" />
              <polyline points="2.5 16.5 12 21 21.5 16.5" />
              <polyline points="2.5 12 12 16.5 21.5 12" />
            </svg>
            <strong>知识沉淀</strong>
            <span>更高效</span>
          </li>
          <li>
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
              <circle cx="11" cy="11" r="7" />
              <path d="M21 21l-4.3-4.3" />
            </svg>
            <strong>精准检索</strong>
            <span>更智能</span>
          </li>
          <li>
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
              <circle cx="12" cy="5.5" r="2.3" />
              <circle cx="5.5" cy="18" r="2.3" />
              <circle cx="18.5" cy="18" r="2.3" />
              <path d="M10.9 7.6L6.6 15.9M13.1 7.6l4.3 8.3M7.8 18h8.4" />
            </svg>
            <strong>知识图谱</strong>
            <span>更深度</span>
          </li>
        </ul>
      </section>

      <!-- 右侧登录卡片 -->
      <section class="login-card">
        <div class="login-card__header">
          <h2>{{ systemStore.systemName }}</h2>
          <p>欢迎登录，开启您的知识探索之旅</p>
        </div>

        <el-form
          ref="formRef"
          :model="loginForm"
          :rules="rules"
          size="large"
          @keyup.enter="handleLogin"
        >
          <el-form-item prop="username">
            <el-input
              v-model="loginForm.username"
              placeholder="请输入账号或邮箱"
              prefix-icon="User"
            />
          </el-form-item>
          <el-form-item prop="password">
            <el-input
              v-model="loginForm.password"
              type="password"
              placeholder="请输入密码"
              prefix-icon="Lock"
              show-password
            />
          </el-form-item>

          <div class="login-card__options">
            <el-checkbox v-model="rememberMe">记住我</el-checkbox>
            <a class="login-card__forgot" href="javascript:void(0)" @click="router.push('/forgot-password')">忘记密码？</a>
          </div>

          <button
            type="button"
            class="login-btn"
            :disabled="loading"
            @click="handleLogin"
          >
            <span v-if="!loading" class="login-btn__label">
              登 录
              <svg class="login-btn__arrow" viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                <path d="M3.5 10h12" />
                <path d="M10.5 4.5L16 10l-5.5 5.5" />
              </svg>
            </span>
            <span v-else class="login-btn__loading"><i /></span>
          </button>
        </el-form>

        <div class="login-card__divider"><span>联系客服</span></div>
        <p class="login-card__copyright">
          {{ systemStore.copyright || '© ' + new Date().getFullYear() + ' AIS. All rights reserved.' }}
        </p>
      </section>
    </main>
  </div>
</template>

<style lang="scss" scoped>
@use '@/assets/styles/variables' as *;

// ============================================================
// Design Tokens (login-specific)
// ============================================================
$login-blue: #2b6de8;
$login-blue-deep: #1a5fd8;
$login-heading: #1b2a4e;
$login-subtitle: #64748b;

// ============================================================
// Page Layout
// ============================================================
.login-page {
  position: relative;
  min-height: 100vh;
  overflow: hidden;
  background: linear-gradient(155deg, #fdfeff 0%, #f2f8ff 45%, #e6f0ff 100%);
}

// ============================================================
// Background Waves
// ============================================================
.login-bg {
  position: absolute;
  inset: 0;
  z-index: 0;
  overflow: hidden;
  pointer-events: none;
  background: linear-gradient(150deg, #fdfeff 0%, #f4f9ff 50%, #eaf3ff 100%);

  // 用大圆的弧线切出「波浪光带」，而非雾状渐变
  &__wave {
    position: absolute;
    border-radius: 50%;

    &--1 { // 右上：深色弧带
      right: -548px; top: -1400px;
      width: 1700px; height: 1700px;
      background: rgba(186, 213, 250, 0.4);
    }

    &--2 { // 右上：浅层盖出月牙弧
      right: -610px; top: -1470px;
      width: 1730px; height: 1730px;
      background: rgba(226, 239, 255, 0.8);
    }

    &--3 { // 左下：深色波浪主体
      left: -950px; bottom: -1880px;
      width: 2300px; height: 2300px;
      background: rgba(170, 200, 245, 0.45);
    }

    &--4 { // 左下：浅层盖出月牙弧
      left: -1050px; bottom: -2000px;
      width: 2350px; height: 2350px;
      background: rgba(214, 233, 254, 0.75);
    }
  }

  &__glow { // 立方体背后柔光
    position: absolute;
    left: 44%; top: 60%;
    width: 760px; height: 540px;
    transform: translate(-50%, -50%);
    border-radius: 50%;
    background: radial-gradient(closest-side, rgba(190, 216, 250, 0.35), rgba(190, 216, 250, 0));
  }
}

// ============================================================
// Top Brand Bar
// ============================================================
.login-topbar {
  position: absolute;
  top: 0; left: 0; right: 0;
  z-index: 3;
  padding: 28px 120px;
}

.login-topbar__brand {
  display: inline-flex;
  align-items: center;
  gap: 14px;
  text-decoration: none;
}

.login-topbar__logo {
  font-size: 28px;
  font-weight: 900;
  letter-spacing: 1px;
  color: $login-blue;
}

.login-topbar__divider {
  width: 1px;
  height: 22px;
  background: #cbd5e1;
}

.login-topbar__name {
  font-size: 16px;
  font-weight: 500;
  color: #334155;
}

// ============================================================
// Center 3D Glass Cube Decoration
// ============================================================
.login-art {
  position: absolute;
  left: 47%;
  top: 55%;
  z-index: 1;
  width: 520px;
  height: 500px;
  transform: translate(-50%, -50%);
  pointer-events: none;
  perspective: 900px;

  &__orbit {
    position: absolute;
    left: 50%;
    border-radius: 50%;

    &--1 {
      top: 58%;
      width: 440px; height: 152px;
      border: 1.5px dashed rgba(59, 130, 246, 0.55);
      transform: translate(-50%, -50%) rotateX(58deg) rotateZ(-14deg);
    }

    &--2 {
      top: 50%;
      width: 300px; height: 104px;
      border: 1.5px solid rgba(59, 130, 246, 0.4);
      transform: translate(-50%, -50%) rotateX(58deg) rotateZ(16deg);
    }
  }

  &__glow {
    position: absolute;
    left: 50%; top: 72%;
    width: 360px; height: 124px;
    transform: translate(-50%, -50%);
    border-radius: 50%;
    background: radial-gradient(closest-side, rgba(59, 130, 246, 0.22), rgba(59, 130, 246, 0));
    filter: blur(6px);
  }

  &__layer {
    position: absolute;
    left: 50%;
    border-radius: 14px;
    border: 1px solid rgba(147, 197, 253, 0.75);
    background: linear-gradient(135deg, rgba(219, 234, 254, 0.55) 0%, rgba(147, 197, 253, 0.38) 100%);
    box-shadow: 0 12px 30px rgba(37, 99, 235, 0.12);
    transform: translate(-50%, -50%) rotateX(58deg) rotateZ(45deg);

    &--1 { top: 68%; width: 230px; height: 230px; }
    &--2 { top: 56%; width: 180px; height: 180px; transform: translate(-57%, -50%) rotateX(58deg) rotateZ(36deg); }
    &--3 { top: 45%; width: 132px; height: 132px; transform: translate(-44%, -50%) rotateX(58deg) rotateZ(54deg); }
  }

  &__cube-wrap {
    position: absolute;
    left: 50%; top: 30%;
    transform: translate(-50%, -50%);
    animation: login-art-float 6s ease-in-out infinite alternate;
  }

  &__cube {
    position: relative;
    width: 84px;
    height: 84px;
    transform-style: preserve-3d;
    transform: rotateX(-30deg) rotateY(-45deg);
  }

  &__face {
    position: absolute;
    inset: 0;
    border-radius: 5px;
    border: 1px solid rgba(255, 255, 255, 0.75);
    box-shadow: inset 0 0 14px rgba(255, 255, 255, 0.28);

    &--top {
      background: linear-gradient(135deg, rgba(230, 242, 255, 0.96) 0%, rgba(178, 210, 255, 0.8) 100%);
      transform: rotateX(90deg) translateZ(42px);
    }

    &--front {
      background: linear-gradient(200deg, rgba(168, 205, 252, 0.7) 0%, rgba(93, 146, 241, 0.55) 100%);
      transform: translateZ(42px);
    }

    &--right {
      background: linear-gradient(160deg, rgba(200, 224, 255, 0.82) 0%, rgba(126, 172, 248, 0.62) 100%);
      transform: rotateY(90deg) translateZ(42px);
    }
  }

  &__dot {
    position: absolute;
    border-radius: 50%;
    background: radial-gradient(circle at 30% 30%, #bfdbfe, #3b82f6);
    box-shadow: 0 0 10px rgba(59, 130, 246, 0.6);

    &--1 { left: 10%; top: 42%; width: 9px; height: 9px; }
    &--2 { left: 88%; top: 36%; width: 7px; height: 7px; }
    &--3 { left: 80%; top: 74%; width: 10px; height: 10px; }
  }
}

@keyframes login-art-float {
  from { transform: translate(-50%, -50%) translateY(-6px); }
  to { transform: translate(-50%, -50%) translateY(8px); }
}

// ============================================================
// Main Layout
// ============================================================
.login-main {
  position: relative;
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 48px;
  width: 100%;
  min-height: 100vh;
  padding: 80px 120px 48px;
  box-sizing: border-box;
}

// ============================================================
// Left Hero
// ============================================================
.login-hero {
  flex: 1;
  max-width: 640px;

  &__title {
    font-size: 52px;
    font-weight: 800;
    line-height: 1.3;
    letter-spacing: 1px;
    color: $login-heading;
  }

  &__ai {
    color: $login-blue;
    font-style: normal;
  }

  &__desc {
    margin-top: 24px;
    font-size: 17px;
    color: #475569;

    i {
      font-style: normal;
      color: #9db4d8;
      margin: 0 10px;
    }
  }

  &__features {
    display: flex;
    align-items: stretch;
    margin-top: 52px;
    padding: 0;
    list-style: none;

    li {
      display: flex;
      flex-direction: column;
      align-items: center;
      gap: 4px;
      padding: 0 40px;
      text-align: center;

      + li { border-left: 1px solid rgba(37, 99, 235, 0.18); }

      svg {
        width: 30px;
        height: 30px;
        margin-bottom: 12px;
        color: $login-blue;
      }

      strong { font-size: 16px; font-weight: 600; color: $login-heading; }
      span { font-size: 14px; color: $login-subtitle; }
    }
  }
}

// ============================================================
// Right Login Card
// ============================================================
.login-card {
  width: 520px;
  flex-shrink: 0;
  padding: 52px 52px 30px;
  box-sizing: border-box;
  background: #ffffff;
  border-radius: 20px;
  box-shadow: 0 24px 64px rgba(37, 99, 235, 0.12), 0 2px 8px rgba(15, 23, 42, 0.04);

  &__header {
    margin-bottom: 30px;

    h2 {
      font-size: 26px;
      font-weight: 800;
      color: $login-heading;
      letter-spacing: 0.5px;
    }

    p {
      margin-top: 12px;
      font-size: 15px;
      color: $login-subtitle;
    }
  }

  &__options {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin: 0 0 20px;

    :deep(.el-checkbox) {
      height: auto;

      .el-checkbox__inner {
        width: 18px;
        height: 18px;
        border-radius: 5px;

        &::after {
          left: 5px;
          top: 2px;
          height: 9px;
          width: 4px;
          border-width: 2px;
        }
      }

      .el-checkbox__label {
        font-size: 14px;
        color: #475569;
        padding-left: 8px;
      }
    }
  }

  &__forgot {
    font-size: 14px;
    color: $login-blue;
    text-decoration: none;
    transition: color 0.2s ease;
    &:hover { color: $login-blue-deep; }
  }

  &__divider {
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 18px;
    margin: 36px 0 16px;

    &::before,
    &::after {
      content: '';
      width: 72px;
      height: 1px;
      background: #dce5f0;
    }

    span { font-size: 13px; color: $login-subtitle; }
  }

  &__copyright {
    text-align: center;
    font-size: 12px;
    color: #94a3b8;
  }

  // ---- Element Plus Input Overrides（白底描边风格）----
  :deep(.el-form-item) { margin-bottom: 16px; }

  :deep(.el-input) {
    .el-input__wrapper {
      height: 50px;
      padding: 0 16px;
      background-color: #ffffff;
      border: 1px solid #dfe6ef;
      border-radius: 12px;
      box-shadow: none;
      transition: all 0.25s cubic-bezier(0.4, 0, 0.2, 1);

      &:hover { border-color: #c3d2e8; }

      &.is-focus {
        border-color: $login-blue;
        box-shadow: 0 0 0 3px rgba($login-blue, 0.12);
      }
    }

    .el-input__prefix .el-icon { color: $text-placeholder; }

    .el-input__inner {
      font-size: 15px;
      color: $login-heading;

      &::placeholder { color: $text-placeholder; }
    }
  }

  :deep(.el-form-item.is-error .el-input__wrapper) {
    border-color: #f56c6c;
  }
}

// ============================================================
// Login Button
// ============================================================
.login-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 100%;
  height: 52px;
  font-size: 17px;
  font-weight: 600;
  color: #ffffff;
  background: linear-gradient(90deg, #4a8dff 0%, #1e63e0 100%);
  border: none;
  border-radius: 12px;
  cursor: pointer;
  box-shadow: 0 4px 14px rgba(37, 99, 235, 0.18);
  transition: all 0.25s cubic-bezier(0.4, 0, 0.2, 1);

  &:hover {
    background: linear-gradient(90deg, #3d83fb 0%, #175ad2 100%);
    box-shadow: 0 6px 18px rgba(37, 99, 235, 0.24);

    .login-btn__arrow { transform: translateX(4px); }
  }

  &:active {
    transform: scale(0.985);
    box-shadow: 0 3px 10px rgba(37, 99, 235, 0.2);
  }

  &:disabled { opacity: 0.7; cursor: not-allowed; }

  &__label {
    display: inline-flex;
    align-items: center;
    gap: 8px;
  }

  &__arrow {
    width: 16px;
    height: 16px;
    letter-spacing: 0;
    transition: transform 0.25s ease;
  }

  &__loading {
    display: inline-flex;
    align-items: center;
    justify-content: center;

    i {
      display: inline-block;
      width: 18px;
      height: 18px;
      border: 2px solid rgba(255, 255, 255, 0.3);
      border-top-color: #ffffff;
      border-radius: 50%;
      animation: login-spin 0.6s linear infinite;
    }
  }
}

@keyframes login-spin {
  to { transform: rotate(360deg); }
}

// ============================================================
// Responsive Design
// ============================================================
@media screen and (max-width: 1440px) {
  .login-art { left: 46%; transform: translate(-50%, -50%) scale(0.75); }
  .login-card { width: 470px; padding: 44px 44px 28px; }
  .login-hero__title { font-size: 42px; }
}

@media screen and (max-width: 1280px) {
  .login-art { display: none; }
  .login-hero__title { font-size: 40px; }
}

@media screen and (max-width: 900px) {
  .login-main { justify-content: center; padding: 72px 24px 40px; }
  .login-hero { display: none; }
}

@media screen and (max-width: 560px) {
  .login-topbar { padding: 20px 24px; }
  .login-card { width: 100%; padding: 32px 24px 20px; }
  .login-card__header h2 { font-size: 20px; }
}
</style>
