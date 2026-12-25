<script setup lang="ts">
import { onUnmounted, ref, watch } from 'vue'
import {
  ApiError,
  grantAccess,
  isUuid,
  listAudit,
  listGrants,
  loginLocal,
  loginOidc,
  logoutSession,
  revokeAccess,
  revokeAllSessions,
  type ActionKind,
  type AuditEntry,
  type FieldKind,
  type GrantEntry,
  type WorkspaceKind,
} from './accessApi'
import {
  clearFormalSession,
  formalSession,
  sessionEpoch,
  sessionNotice,
  setFormalSession,
} from './sessionStore'

const MAX_REASON_LENGTH = 300

const mode = ref<'LOCAL' | 'OIDC'>('LOCAL')
const busy = ref(false)
const error = ref('')
const feedback = ref('')

// Session stays strictly in memory; never written to sessionStorage or localStorage.
const session = formalSession

const merchantId = ref('')
const username = ref('')
const password = ref('')
const oidcToken = ref('')

const storeId = ref('')
const targetSubjectId = ref('')
const workspace = ref<WorkspaceKind>('PRODUCT')
const objectId = ref('')
const field = ref<FieldKind>('SUMMARY')
const action = ref<ActionKind>('READ')
const reason = ref('')

const queriedScope = ref<{ storeId: string, targetSubjectId: string } | null>(null)
const grants = ref<GrantEntry[]>([])
const audits = ref<AuditEntry[]>([])

let activeController: AbortController | null = null
let sessionSeq = 0
let querySeq = 0
let clearingLocally = false

function abortActiveRequest() {
  if (activeController) {
    activeController.abort()
    activeController = null
  }
}

function startController(): AbortController {
  abortActiveRequest()
  const controller = new AbortController()
  activeController = controller
  return controller
}

function finishController(controller: AbortController) {
  if (activeController === controller) {
    activeController = null
  }
}

function clearStatus() {
  error.value = ''
  feedback.value = ''
}

function clearQueryResults() {
  grants.value = []
  audits.value = []
  queriedScope.value = null
}

function clearSecrets() {
  password.value = ''
  oidcToken.value = ''
}

function resetAdminForm() {
  storeId.value = ''
  targetSubjectId.value = ''
  workspace.value = 'PRODUCT'
  objectId.value = ''
  field.value = 'SUMMARY'
  action.value = 'READ'
  reason.value = ''
}

function clearSessionState(clearLoginIdentity = false) {
  sessionSeq += 1
  querySeq += 1
  abortActiveRequest()
  clearingLocally = true
  try {
    clearFormalSession()
  } finally {
    clearingLocally = false
  }
  clearQueryResults()
  clearSecrets()
  resetAdminForm()
  if (clearLoginIdentity) {
    merchantId.value = ''
    username.value = ''
  }
}

function switchMode(next: 'LOCAL' | 'OIDC') {
  if (busy.value) return
  mode.value = next
  clearSecrets()
  clearStatus()
}

watch(sessionEpoch, () => {
  if (!session.value && !clearingLocally) {
    sessionSeq += 1
    querySeq += 1
    abortActiveRequest()
    clearQueryResults()
    clearSecrets()
    resetAdminForm()
    clearStatus()
    if (sessionNotice.value) {
      error.value = sessionNotice.value
    }
  }
}, { flush: 'sync' })

watch(storeId, () => {
  querySeq += 1
  clearQueryResults()
})

watch(targetSubjectId, () => {
  querySeq += 1
  grants.value = []
  queriedScope.value = null
})

onUnmounted(() => {
  sessionSeq += 1
  querySeq += 1
  abortActiveRequest()
})

function reportError(err: unknown) {
  if (err instanceof ApiError) {
    if (err.aborted) return
    error.value = err.message
    if (err.status === 401) {
      clearSessionState(false)
    } else if (err.status === 403) {
      clearQueryResults()
    }
  } else {
    error.value = '操作失败，请重试。'
  }
}

async function handleSignIn() {
  if (busy.value) return
  clearStatus()
  if (mode.value === 'LOCAL') {
    if (!isUuid(merchantId.value)) {
      error.value = '请填写合法的商家 UUID（merchantId）。'
      return
    }
    if (!username.value.trim() || !password.value) {
      error.value = '请输入账号和密码。'
      return
    }
  } else if (!oidcToken.value.trim()) {
    error.value = '请粘贴 OIDC ID Token。'
    return
  }

  busy.value = true
  clearQueryResults()
  const controller = startController()
  const mySessionSeq = ++sessionSeq
  try {
    const nextSession = mode.value === 'LOCAL'
      ? await loginLocal(merchantId.value, username.value, password.value, { signal: controller.signal })
      : await loginOidc(oidcToken.value, { signal: controller.signal })
    if (mySessionSeq !== sessionSeq) return
    setFormalSession(nextSession)
    feedback.value = `已建立正式会话（${nextSession.authMethod}）：${nextSession.displayName}`
  } catch (err) {
    if (mySessionSeq === sessionSeq) {
      reportError(err)
    }
  } finally {
    finishController(controller)
    clearSecrets()
    busy.value = false
  }
}

async function handleSignOut(all: boolean) {
  if (busy.value || !session.value) return
  clearStatus()
  busy.value = true
  const controller = startController()
  const token = session.value.accessToken
  const mySessionSeq = sessionSeq
  try {
    if (all) {
      const res = await revokeAllSessions(token, { signal: controller.signal })
      if (mySessionSeq !== sessionSeq) return
      clearSessionState(true)
      feedback.value = `已吊销当前账号全部会话（tokenVersion=${res.tokenVersion}）。`
    } else {
      await logoutSession(token, { signal: controller.signal })
      if (mySessionSeq !== sessionSeq) return
      clearSessionState(true)
      feedback.value = '已退出当前正式会话。'
    }
  } catch (err) {
    if (mySessionSeq === sessionSeq) {
      // Always clear local in-memory session fail-closed on sign-out or 401/403, while reporting server failure.
      if (!all || (err instanceof ApiError && (err.status === 401 || err.status === 403))) {
        clearSessionState(!all)
      }
      reportError(err)
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}

async function loadScopeLists(
  token: string,
  targetStore: string,
  targetUser: string,
  signal: AbortSignal,
) {
  const mySessionSeq = sessionSeq
  const myQuerySeq = ++querySeq
  const [grantRows, auditRows] = await Promise.all([
    listGrants(token, targetStore, targetUser, { signal }),
    listAudit(token, targetStore, 30, { signal }),
  ])
  const stillActive = mySessionSeq === sessionSeq
    && myQuerySeq === querySeq
    && session.value?.accessToken === token
    && storeId.value.trim().toLowerCase() === targetStore.toLowerCase()
    && targetSubjectId.value.trim().toLowerCase() === targetUser.toLowerCase()
  if (!stillActive) {
    return { committed: false, grantRows, auditRows }
  }
  grants.value = grantRows
  audits.value = auditRows
  queriedScope.value = { storeId: targetStore, targetSubjectId: targetUser }
  return { committed: true, grantRows, auditRows }
}

async function refreshStoreAccess() {
  if (busy.value || !session.value) return
  clearStatus()
  const targetStore = storeId.value.trim()
  const targetUser = targetSubjectId.value.trim()
  if (!isUuid(targetStore) || !isUuid(targetUser)) {
    clearQueryResults()
    error.value = '查询授权需要合法的店铺 UUID（storeId）和成员 UUID（targetSubjectId）。'
    return
  }
  busy.value = true
  const controller = startController()
  const mySessionSeq = sessionSeq
  try {
    const { committed, grantRows, auditRows } = await loadScopeLists(
      session.value.accessToken,
      targetStore,
      targetUser,
      controller.signal,
    )
    if (committed) {
      feedback.value = `已同步 ${grantRows.length} 条字段授权与 ${auditRows.length} 条审计记录。`
    }
  } catch (err) {
    if (mySessionSeq === sessionSeq) {
      clearQueryResults()
      reportError(err)
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}

async function handleGrant() {
  if (busy.value || !session.value) return
  clearStatus()
  const targetStore = storeId.value.trim()
  const targetUser = targetSubjectId.value.trim()
  const targetObj = objectId.value.trim()
  const grantReason = reason.value.trim()
  if (!isUuid(targetStore) || !isUuid(targetUser) || !isUuid(targetObj)) {
    error.value = '授权需要合法的 storeId、targetSubjectId 和 objectId UUID。'
    return
  }
  if (!grantReason || grantReason.length > MAX_REASON_LENGTH) {
    error.value = `请填写 1 至 ${MAX_REASON_LENGTH} 字以内的授权原因（审计必填）。`
    return
  }
  busy.value = true
  const controller = startController()
  const token = session.value.accessToken
  const mySessionSeq = sessionSeq
  let changed = false
  try {
    const res = await grantAccess(token, {
      storeId: targetStore,
      targetSubjectId: targetUser,
      workspace: workspace.value,
      objectId: targetObj,
      field: field.value,
      action: action.value,
      reason: grantReason,
    }, { signal: controller.signal })
    changed = res.changed
  } catch (err) {
    if (mySessionSeq === sessionSeq) {
      reportError(err)
    }
    finishController(controller)
    busy.value = false
    return
  }
  try {
    if (mySessionSeq !== sessionSeq || !session.value) {
      finishController(controller)
      busy.value = false
      return
    }
    const { committed } = await loadScopeLists(token, targetStore, targetUser, controller.signal)
    if (committed) {
      feedback.value = changed ? '字段授权已生效并写入审计日志。' : '该授权已存在，无需重复写入。'
    }
  } catch (err) {
    if (mySessionSeq === sessionSeq) {
      clearQueryResults()
      reportError(err)
      if (error.value) {
        error.value = `授权变更已提交，但刷新列表失败：${error.value}`
      }
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}

async function handleRevoke(entry: GrantEntry) {
  if (busy.value || !session.value) return
  clearStatus()
  const revokeReason = reason.value.trim() || '管理设置即时撤权'
  if (revokeReason.length > MAX_REASON_LENGTH) {
    error.value = `撤权原因不得超过 ${MAX_REASON_LENGTH} 字。`
    return
  }
  busy.value = true
  const controller = startController()
  const token = session.value.accessToken
  const mySessionSeq = sessionSeq
  try {
    await revokeAccess(token, {
      storeId: entry.storeId,
      targetSubjectId: entry.subjectId,
      workspace: entry.workspace,
      objectId: entry.objectId,
      field: entry.field,
      action: entry.action,
      reason: revokeReason,
    }, { signal: controller.signal })
  } catch (err) {
    if (mySessionSeq === sessionSeq) {
      reportError(err)
    }
    finishController(controller)
    busy.value = false
    return
  }
  try {
    if (mySessionSeq !== sessionSeq || !session.value) {
      finishController(controller)
      busy.value = false
      return
    }
    const { committed } = await loadScopeLists(token, entry.storeId, entry.subjectId, controller.signal)
    if (committed) {
      feedback.value = '已即时撤权，目标成员下次读取/导出/重放将立即被拒。'
    }
  } catch (err) {
    if (mySessionSeq === sessionSeq) {
      clearQueryResults()
      reportError(err)
      if (error.value) {
        error.value = `撤权已提交，但刷新列表失败：${error.value}`
      }
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}
</script>

<template>
  <div class="access-panel" aria-label="正式认证与多店字段级授权管理">
    <section class="access-card">
      <h2>正式双轨认证（Local / OIDC）</h2>
      <p class="access-hint">
        与本机演示模式隔离；后端默认 fail-closed（未启用 <code>workbench.auth.mode</code> 时返回 403）。会话令牌仅保留在当前页面内存，不写入浏览器持久化存储。
      </p>

      <div v-if="error" role="alert" class="access-alert">{{ error }}</div>
      <div v-if="feedback" role="status" class="access-ok">{{ feedback }}</div>

      <template v-if="!session">
        <div class="access-tabs" role="group" aria-label="认证轨道">
          <button type="button" :aria-pressed="mode === 'LOCAL'" :disabled="busy" @click="switchMode('LOCAL')">本地受控账号</button>
          <button type="button" :aria-pressed="mode === 'OIDC'" :disabled="busy" @click="switchMode('OIDC')">OIDC 令牌</button>
        </div>

        <form v-if="mode === 'LOCAL'" class="access-grid" @submit.prevent="handleSignIn">
          <label class="access-field">
            <span>商家 UUID</span>
            <input v-model="merchantId" name="merchantId" :disabled="busy" placeholder="00000000-0000-0000-0000-000000000000" />
          </label>
          <label class="access-field">
            <span>用户名</span>
            <input v-model="username" name="username" :disabled="busy" autocomplete="username" placeholder="store-admin" />
          </label>
          <label class="access-field">
            <span>密码</span>
            <input v-model="password" type="password" name="password" :disabled="busy" autocomplete="current-password" />
          </label>
          <div class="access-actions">
            <button type="submit" class="primary" :disabled="busy">{{ busy ? '提交中...' : '正式登录' }}</button>
          </div>
        </form>

        <form v-else class="access-grid" @submit.prevent="handleSignIn">
          <label class="access-field">
            <span>OIDC ID Token</span>
            <input v-model="oidcToken" type="password" name="idToken" autocomplete="off" :disabled="busy" placeholder="粘贴已签发的 OIDC JWT" />
          </label>
          <div class="access-actions">
            <button type="submit" class="primary" :disabled="busy">{{ busy ? '验证中...' : 'OIDC 登录' }}</button>
          </div>
        </form>
      </template>

      <template v-else>
        <dl>
          <dt>正式会话身份</dt><dd>{{ session.displayName }}（{{ session.authMethod }}）</dd>
          <dt>商家 / 成员 UUID</dt><dd><code>{{ session.merchantId }}</code> / <code>{{ session.subjectId }}</code></dd>
          <dt>会话过期时间</dt><dd>{{ session.expiresAt }}</dd>
        </dl>
        <div class="access-actions">
          <button type="button" :disabled="busy" @click="handleSignOut(false)">退出当前会话</button>
          <button type="button" class="danger" :disabled="busy" @click="handleSignOut(true)">吊销全部会话</button>
        </div>
      </template>
    </section>

    <section v-if="session" class="access-card">
      <h2>多店字段级授权管理</h2>
      <p class="access-hint">
        店铺管理员仅管理授权边界，不隐含业务原文查看权，且职责分离禁止为自己增权。撤权后下次读取、导出与重放即时失效。
      </p>

      <div class="access-grid">
        <label class="access-field">
          <span>店铺 UUID（storeId）</span>
          <input v-model="storeId" name="storeId" :disabled="busy" placeholder="店铺 UUID" />
        </label>
        <label class="access-field">
          <span>目标成员 UUID（targetSubjectId）</span>
          <input v-model="targetSubjectId" name="targetSubjectId" :disabled="busy" placeholder="成员 UUID" />
        </label>
        <label class="access-field">
          <span>业务域（workspace）</span>
          <select v-model="workspace" aria-label="业务域" :disabled="busy">
            <option value="PRODUCT">PRODUCT（商品与内容）</option>
            <option value="CASE">CASE（客服与问题）</option>
          </select>
        </label>
        <label class="access-field">
          <span>对象 UUID（objectId）</span>
          <input v-model="objectId" name="objectId" :disabled="busy" placeholder="业务对象 UUID" />
        </label>
        <label class="access-field">
          <span>字段级别（field）</span>
          <select v-model="field" aria-label="字段级别" :disabled="busy">
            <option value="SUMMARY">SUMMARY（摘要）</option>
            <option value="ORIGINAL">ORIGINAL（原文）</option>
            <option value="ATTACHMENT">ATTACHMENT（附件）</option>
          </select>
        </label>
        <label class="access-field">
          <span>操作权限（action）</span>
          <select v-model="action" aria-label="操作权限" :disabled="busy">
            <option value="READ">READ（只读）</option>
            <option value="MODEL_INPUT">MODEL_INPUT（入模）</option>
            <option value="EXPORT">EXPORT（导出）</option>
            <option value="EDIT">EDIT（编辑）</option>
            <option value="REVIEW">REVIEW（审定）</option>
            <option value="READ_PUBLIC">READ_PUBLIC（公开可读）</option>
          </select>
        </label>
        <label class="access-field">
          <span>变更原因（审计留痕，最多 300 字）</span>
          <input v-model="reason" name="reason" :disabled="busy" maxlength="300" placeholder="例如：运营交接授权" />
        </label>
      </div>

      <div class="access-actions">
        <button type="button" :disabled="busy" @click="refreshStoreAccess">查询授权与审计</button>
        <button type="button" class="primary" :disabled="busy" @click="handleGrant">授予字段权限</button>
      </div>

      <p v-if="queriedScope" class="access-hint">
        当前结果范围：店铺 <code>{{ queriedScope.storeId }}</code> · 成员 <code>{{ queriedScope.targetSubjectId }}</code>
      </p>

      <table v-if="grants.length" class="access-table" aria-label="当前字段授权列表">
        <thead>
          <tr>
            <th>业务域</th>
            <th>对象 UUID</th>
            <th>字段</th>
            <th>动作</th>
            <th>管理</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="g in grants" :key="[g.storeId, g.subjectId, g.workspace, g.objectId, g.field, g.action].join(':')">
            <td>{{ g.workspace }}</td>
            <td><code>{{ g.objectId }}</code></td>
            <td>{{ g.field }}</td>
            <td>{{ g.action }}</td>
            <td>
              <button type="button" class="danger" :disabled="busy" @click="handleRevoke(g)">立即撤权</button>
            </td>
          </tr>
        </tbody>
      </table>

      <table v-if="audits.length" class="access-table" aria-label="授权变更审计日志">
        <thead>
          <tr>
            <th>变更</th>
            <th>目标成员</th>
            <th>业务域 / 字段 / 动作</th>
            <th>原因</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="a in audits" :key="a.id">
            <td>{{ a.mutation }}</td>
            <td><code>{{ a.targetSubjectId }}</code></td>
            <td>{{ a.workspace }} · {{ a.field }} · {{ a.action }}</td>
            <td>{{ a.reason }}</td>
          </tr>
        </tbody>
      </table>
    </section>
  </div>
</template>

<style scoped src="./settings.css"></style>
