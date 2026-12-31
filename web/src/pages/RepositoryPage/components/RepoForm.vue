<script setup lang="ts">
import { onBeforeUnmount, ref } from 'vue'
import { normalizeReviewPrompt, splitPaths, type Repository } from '@/business/repository'
import { saveRepository } from '@/requests/repositories'
import { messageOf } from '@/utils/request'
const props = defineProps<{ repository?: Repository; canCancel: boolean }>()
const emit = defineEmits<{ saved: [Repository]; cancel: [] }>()
const url = ref(props.repository?.url || '')
const standards = ref(props.repository?.standardPaths.join('\n') || '')
const specs = ref(props.repository?.specPaths.join('\n') || '')
const reviewPrompt = ref(props.repository?.reviewPrompt ?? '')
const busy = ref(false)
const error = ref('')
let active = true
onBeforeUnmount(() => {
  active = false
})
async function save() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try {
    const normalizedPrompt = normalizeReviewPrompt(reviewPrompt.value)
    const saved = await saveRepository(
      {
        url: url.value.trim(),
        standardPaths: splitPaths(standards.value),
        specPaths: splitPaths(specs.value),
        reviewPrompt: normalizedPrompt,
      },
      props.repository?.id,
    )
    if (!active) return
    url.value = saved.url
    standards.value = saved.standardPaths.join('\n')
    specs.value = saved.specPaths.join('\n')
    reviewPrompt.value = saved.reviewPrompt ?? ''
    emit('saved', saved)
  } catch (e) {
    if (active) error.value = messageOf(e)
  } finally {
    if (active) busy.value = false
  }
}
</script>
<template>
  <form class="panel" @submit.prevent="save">
    <div class="panel-heading">
      <p class="eyebrow">01 / SOURCE</p>
      <h2>{{ repository ? '仓库与文档' : '添加仓库' }}</h2>
    </div>
    <fieldset class="fields" :disabled="busy">
      <div class="field">
        <label for="repo-url">仓库链接</label
        ><input
          id="repo-url"
          v-model="url"
          data-testid="repo-url"
          type="url"
          placeholder="https://github.com/owner/repository"
          :readonly="!!repository"
          required
        />
        <p class="field-hint">
          {{
            repository
              ? '仓库身份已固定。如需评审其他仓库，请添加新仓库。'
              : '输入 GitHub（HTTPS）或已配置 GitLab 实例的仓库主页链接（支持多级子组与纯 IP 地址）。'
          }}
        </p>
      </div>
      <div class="path-fields">
        <div class="field">
          <label for="repo-standards">Coding Standard 路径</label
          ><textarea
            id="repo-standards"
            v-model="standards"
            data-testid="repo-standards"
            rows="3"
            placeholder="coding-standard.md"
            aria-describedby="path-help"
          />
        </div>
        <div class="field">
          <label for="repo-specs">Spec 路径</label
          ><textarea
            id="repo-specs"
            v-model="specs"
            data-testid="repo-specs"
            rows="3"
            placeholder="docs/spec/"
            aria-describedby="path-help"
          />
        </div>
      </div>
      <p id="path-help" class="field-hint">
        每行填写一个仓库内的相对文件或目录路径；留空使用默认发现规则。
      </p>
      <div class="field">
        <label for="repo-review-prompt">审查规则 Prompt</label
        ><textarea
          id="repo-review-prompt"
          v-model="reviewPrompt"
          data-testid="repo-review-prompt"
          rows="5"
          placeholder="例如：&#10;1. 禁止在循环内调用数据库或远程 RPC&#10;2. 金额计算必须使用 BigDecimal"
          aria-describedby="review-prompt-help"
        />
        <p id="review-prompt-help" class="field-hint">
          可选，支持多行自然语言审查规则（UTF-8，不超过 64
          KiB）。审查时自动生效并优先于通用坏味道；留空则仅按仓库文档与指令审查。
        </p>
      </div>
    </fieldset>
    <p v-if="error" class="error-text" role="alert">{{ error }}</p>
    <div class="actions">
      <button class="button primary" data-testid="repo-save" type="submit" :disabled="busy">
        {{ busy ? '正在保存…' : '保存配置' }}</button
      ><button
        v-if="canCancel"
        class="button subtle"
        type="button"
        :disabled="busy"
        @click="emit('cancel')"
      >
        取消
      </button>
    </div>
  </form>
</template>
