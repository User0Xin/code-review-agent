<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import type { Repository } from '@/business/repository'
import { rotateWebhookSecret } from '@/requests/repositories'
import { useRepositories } from '@/stores/repositories'
import { copyToClipboard } from '@/utils/clipboard'
import { messageOf } from '@/utils/request'
import { workbenchToken } from '@/utils/session'

const props = defineProps<{ repository: Repository }>()
const emit = defineEmits<{ changed: [Repository] }>()
const repositories = useRepositories()

const revealed = ref(false)
const confirmingRotate = ref(false)
const busy = ref(false)
const notice = ref('')
const error = ref('')

let active = true
let opVersion = 0
onBeforeUnmount(() => {
  active = false
})

const webhookUrl = computed(
  () =>
    `${window.location.origin}${props.repository.webhookPath || '/gitlab/webhooks/merge-requests'}`,
)

function openConfirm() {
  if (busy.value) return
  error.value = ''
  confirmingRotate.value = true
}

async function copyField(value: string, successText: string, fieldName: string) {
  if (busy.value) return
  const own = ++opVersion
  notice.value = ''
  error.value = ''
  if (!value) {
    error.value = `当前没有可复制的 ${fieldName}。`
    return
  }
  const ok = await copyToClipboard(value)
  if (!active || own !== opVersion || busy.value) return
  if (ok) {
    notice.value = successText
  } else {
    error.value = `无法自动复制 ${fieldName}，请选中输入框内容手动复制。`
  }
}

async function rotate() {
  if (busy.value) return
  const repoId = props.repository.id
  const token = workbenchToken.value
  const own = ++opVersion
  busy.value = true
  notice.value = ''
  error.value = ''
  try {
    const fresh = await rotateWebhookSecret(repoId)
    if (
      active &&
      own === opVersion &&
      props.repository.id === repoId &&
      workbenchToken.value === token
    ) {
      emit('changed', fresh)
      notice.value = 'Webhook 密钥已重新生成，请同步更新 GitLab 配置。'
    } else if (
      token &&
      workbenchToken.value === token &&
      repositories.items.some((item) => item.id === fresh.id)
    ) {
      // 切换仓库导致旧卡片卸载后，仍同步更新当前会话缓存中对应仓库的新密钥，不污染当前仓库提示。
      repositories.upsert(fresh)
    }
  } catch (e) {
    if (
      active &&
      own === opVersion &&
      props.repository.id === repoId &&
      workbenchToken.value === token
    ) {
      error.value = messageOf(e)
    }
  } finally {
    if (active && own === opVersion) {
      busy.value = false
      confirmingRotate.value = false
    }
  }
}
</script>
<template>
  <section class="panel" data-testid="gitlab-webhook-panel" aria-labelledby="gitlab-webhook-title">
    <div class="panel-heading">
      <p class="eyebrow">GITLAB WEBHOOK</p>
      <h2 id="gitlab-webhook-title">GitLab Webhook 接入</h2>
      <p class="field-hint">
        为当前被审查仓库配置独立的 Merge Request
        Hook，收到新建、重开或推送新提交的合并请求时自动触发审查。
      </p>
    </div>
    <div class="webhook-fields">
      <div class="field">
        <label for="gitlab-webhook-url">Webhook URL</label>
        <div class="webhook-row">
          <input
            id="gitlab-webhook-url"
            data-testid="gitlab-webhook-url"
            class="mono-input"
            type="text"
            readonly
            :value="webhookUrl"
          />
          <div class="webhook-actions">
            <button
              class="button"
              type="button"
              data-testid="gitlab-webhook-url-copy"
              :disabled="busy"
              @click="copyField(webhookUrl, 'Webhook URL 已复制。', 'Webhook URL')"
            >
              复制链接
            </button>
          </div>
        </div>
      </div>
      <div class="field">
        <label for="gitlab-webhook-secret">Secret Token</label>
        <div class="webhook-row">
          <input
            id="gitlab-webhook-secret"
            data-testid="gitlab-webhook-secret"
            class="mono-input"
            :type="revealed ? 'text' : 'password'"
            readonly
            autocomplete="off"
            spellcheck="false"
            :value="repository.webhookSecret ?? ''"
          />
          <div class="webhook-actions">
            <button
              class="button"
              type="button"
              data-testid="gitlab-webhook-secret-toggle"
              :aria-pressed="revealed"
              @click="revealed = !revealed"
            >
              {{ revealed ? '隐藏密钥' : '显示密钥' }}
            </button>
            <button
              class="button"
              type="button"
              data-testid="gitlab-webhook-secret-copy"
              :disabled="busy || !repository.webhookSecret"
              @click="
                copyField(repository.webhookSecret ?? '', 'Secret Token 已复制。', 'Secret Token')
              "
            >
              复制密钥
            </button>
            <button
              class="button"
              type="button"
              data-testid="gitlab-webhook-secret-rotate"
              :disabled="busy"
              @click="openConfirm"
            >
              重新生成密钥
            </button>
          </div>
        </div>
      </div>
      <div
        v-if="confirmingRotate"
        class="confirm-strip"
        data-testid="gitlab-webhook-rotate-confirm-strip"
      >
        <span>重新生成后旧密钥立即失效，请同步更新 GitLab 项目中的 Webhook Secret token。</span>
        <button
          class="button"
          type="button"
          data-testid="gitlab-webhook-secret-rotate-confirm"
          :disabled="busy"
          @click="rotate"
        >
          确认重新生成
        </button>
        <button
          class="button subtle"
          type="button"
          data-testid="gitlab-webhook-secret-rotate-cancel"
          :disabled="busy"
          @click="confirmingRotate = false"
        >
          取消
        </button>
      </div>
    </div>
    <p v-if="busy || notice" class="field-hint webhook-feedback" role="status">
      {{ busy ? '正在重新生成密钥…' : notice }}
    </p>
    <p v-if="error" class="error-text webhook-feedback" role="alert">{{ error }}</p>
    <div class="webhook-guide">
      <h3>GitLab 配置步骤</h3>
      <ol class="webhook-steps">
        <li>
          打开 GitLab 项目的 <code>Settings -&gt; Webhooks</code>，填入上方
          <strong>Webhook URL</strong> 与 <strong>Secret Token</strong>；
        </li>
        <li>
          Trigger 勾选
          <strong>Merge request events</strong>（自动触发新建、重开及推送新提交的合并请求审查）；
        </li>
        <li>
          若审查服务入口使用内网 HTTP 或自签 HTTPS 证书，请按实际证书情况在 GitLab Webhook 中设置
          <strong>SSL verification</strong>。
        </li>
      </ol>
    </div>
  </section>
</template>
