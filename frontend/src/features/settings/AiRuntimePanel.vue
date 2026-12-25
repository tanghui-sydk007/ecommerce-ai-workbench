<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { ApiError, isUuid, type FieldKind, type WorkspaceKind } from './accessApi'
import {
  activateCapability,
  executeCapability,
  isCapabilityCode,
  isCapabilityVersion,
  listAiAudit,
  listCapabilities,
  registerCapability,
  retireCapability,
  trialCapability,
  type CapabilityEntry,
  type ExecutionResultEntry,
  type ModelTierKind,
  type ProviderModeKind,
  type PurposeKind,
} from './aiApi'
import { clearFormalSession, formalSession, sessionEpoch } from './sessionStore'

const VALID_FIELDS: readonly FieldKind[] = ['SUMMARY', 'ORIGINAL', 'ATTACHMENT']
const DEFAULT_SECTIONS_JSON = '{\n  "SUMMARY": {\n    "title": "Cable Tray B2"\n  }\n}'

const session = formalSession
const busy = ref(false)
const error = ref('')
const feedback = ref('')

const storeId = ref('')
const workspace = ref<WorkspaceKind>('PRODUCT')
const objectId = ref('')

const code = ref('spec.extract')
const version = ref('v1')
const allowedFields = ref<FieldKind[]>(['SUMMARY'])
const tier = ref<ModelTierKind>('FAST')
const providerMode = ref<ProviderModeKind>('FIXED_OFFLINE')
const maxUnits = ref(5)

const evidenceRevision = ref(2)
const sectionsJson = ref(DEFAULT_SECTIONS_JSON)

const capabilities = ref<CapabilityEntry[]>([])
const audits = ref<ExecutionResultEntry[]>([])
const lastExecution = ref<ExecutionResultEntry | null>(null)
const queriedScope = ref<{ storeId: string, workspace: WorkspaceKind, objectId: string } | null>(null)

const purpose = computed<PurposeKind>(() => (workspace.value === 'PRODUCT' ? 'SPEC_REVIEW' : 'CUSTOMER_REPLY'))

let activeController: AbortController | null = null
let querySeq = 0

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
  capabilities.value = []
  audits.value = []
  lastExecution.value = null
  queriedScope.value = null
}

function resetForm() {
  storeId.value = ''
  workspace.value = 'PRODUCT'
  objectId.value = ''
  code.value = 'spec.extract'
  version.value = 'v1'
  allowedFields.value = ['SUMMARY']
  tier.value = 'FAST'
  providerMode.value = 'FIXED_OFFLINE'
  maxUnits.value = 5
  evidenceRevision.value = 2
  sectionsJson.value = DEFAULT_SECTIONS_JSON
  clearQueryResults()
  clearStatus()
}

watch(sessionEpoch, () => {
  querySeq += 1
  abortActiveRequest()
  resetForm()
}, { flush: 'sync' })

watch([storeId, workspace, objectId], () => {
  querySeq += 1
  clearQueryResults()
})

onUnmounted(() => {
  querySeq += 1
  abortActiveRequest()
})

function newRequestId(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return '00000000-0000-4000-8000-' + String(Date.now()).padStart(12, '0').slice(-12)
}

function toggleField(f: FieldKind) {
  if (busy.value) return
  if (allowedFields.value.includes(f)) {
    allowedFields.value = allowedFields.value.filter(item => item !== f)
  } else {
    allowedFields.value = [...allowedFields.value, f]
  }
}

function reportError(err: unknown) {
  if (err instanceof ApiError) {
    if (err.aborted) return
    error.value = err.message
    if (err.status === 401) {
      clearFormalSession(err.message)
    } else if (err.status === 403) {
      clearQueryResults()
    }
  } else {
    error.value = 'AI 底座操作失败，请重试。'
  }
}

function parseSectionsInput(): Partial<Record<FieldKind, Record<string, unknown>>> | null {
  let parsed: unknown
  try {
    parsed = JSON.parse(sectionsJson.value)
  } catch {
    error.value = '输入载荷必须是合法的 JSON 对象（按 SUMMARY / ORIGINAL / ATTACHMENT 分组）。'
    return null
  }
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
    error.value = '输入载荷顶层必须是 JSON 对象。'
    return null
  }
  const sections: Partial<Record<FieldKind, Record<string, unknown>>> = {}
  for (const [k, v] of Object.entries(parsed as Record<string, unknown>)) {
    if (!VALID_FIELDS.includes(k as FieldKind)) {
      error.value = `不支持的字段分组：${k}（仅允许 SUMMARY、ORIGINAL、ATTACHMENT）。`
      return null
    }
    if (!v || typeof v !== 'object' || Array.isArray(v)) {
      error.value = `字段分组 ${k} 的值必须是 JSON 对象。`
      return null
    }
    sections[k as FieldKind] = v as Record<string, unknown>
  }
  return sections
}

async function loadScopeData(
  token: string,
  targetStore: string,
  targetWorkspace: WorkspaceKind,
  targetObject: string,
  signal: AbortSignal,
  expectedEpoch: number,
) {
  if (expectedEpoch !== sessionEpoch.value || session.value?.accessToken !== token) {
    return { committed: false, capRows: [] as CapabilityEntry[], auditRows: [] as ExecutionResultEntry[] }
  }
  const myQuerySeq = ++querySeq
  const [capRows, auditRows] = await Promise.all([
    listCapabilities(token, targetStore, targetWorkspace, targetObject, { signal }),
    listAiAudit(token, targetStore, targetWorkspace, targetObject, { signal }),
  ])
  const stillActive = expectedEpoch === sessionEpoch.value
    && myQuerySeq === querySeq
    && session.value?.accessToken === token
    && storeId.value.trim().toLowerCase() === targetStore.toLowerCase()
    && workspace.value === targetWorkspace
    && objectId.value.trim().toLowerCase() === targetObject.toLowerCase()
  if (!stillActive) {
    return { committed: false, capRows, auditRows }
  }
  capabilities.value = capRows
  audits.value = auditRows
  queriedScope.value = { storeId: targetStore, workspace: targetWorkspace, objectId: targetObject }
  return { committed: true, capRows, auditRows }
}

async function refreshAiScope() {
  if (busy.value || !session.value) return
  clearStatus()
  const targetStore = storeId.value.trim()
  const targetObject = objectId.value.trim()
  const targetWorkspace = workspace.value
  if (!isUuid(targetStore) || !isUuid(targetObject)) {
    clearQueryResults()
    error.value = '查询 AI 能力目录需要合法的店铺 UUID（storeId）和对象 UUID（objectId）。'
    return
  }
  busy.value = true
  const controller = startController()
  const myEpoch = sessionEpoch.value
  try {
    const { committed, capRows, auditRows } = await loadScopeData(
      session.value.accessToken,
      targetStore,
      targetWorkspace,
      targetObject,
      controller.signal,
      myEpoch,
    )
    if (committed) {
      feedback.value = `已加载 ${capRows.length} 个能力版本与 ${auditRows.length} 条 AI 运行审计记录。`
    }
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      clearQueryResults()
      reportError(err)
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}

async function handleRegisterDraft() {
  if (busy.value || !session.value) return
  clearStatus()
  const targetStore = storeId.value.trim()
  const targetObject = objectId.value.trim()
  const targetWorkspace = workspace.value
  const capCode = code.value.trim()
  const capVersion = version.value.trim()
  if (!isUuid(targetStore) || !isUuid(targetObject)) {
    error.value = '注册能力需要合法的 storeId 和 objectId UUID。'
    return
  }
  if (!isCapabilityCode(capCode) || !isCapabilityVersion(capVersion)) {
    error.value = '能力编码需为小写字母开头的 2-64 位标识（如 spec.extract），版本需为 v1、v2 等格式。'
    return
  }
  if (!allowedFields.value.length) {
    error.value = '请至少勾选一个允许入模字段（SUMMARY / ORIGINAL / ATTACHMENT）。'
    return
  }
  const units = Number(maxUnits.value)
  if (!Number.isInteger(units) || units < 1 || units > 100) {
    error.value = '单次预算上限（maxUnits）必须为 1 至 100 的整数。'
    return
  }

  busy.value = true
  const controller = startController()
  const token = session.value.accessToken
  const myEpoch = sessionEpoch.value
  try {
    await registerCapability(token, {
      storeId: targetStore,
      workspace: targetWorkspace,
      objectId: targetObject,
      code: capCode,
      version: capVersion,
      purpose: purpose.value,
      allowedFields: [...allowedFields.value],
      tier: tier.value,
      providerMode: providerMode.value,
      maxUnits: units,
    }, { signal: controller.signal })
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      reportError(err)
    }
    finishController(controller)
    busy.value = false
    return
  }
  try {
    if (myEpoch !== sessionEpoch.value || !session.value) return
    const { committed } = await loadScopeData(token, targetStore, targetWorkspace, targetObject, controller.signal, myEpoch)
    if (committed) {
      feedback.value = `已登记能力草稿 ${capCode}@${capVersion}（DRAFT），可发起受控试跑。`
    }
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      clearQueryResults()
      reportError(err)
      if (error.value) error.value = `能力草稿已登记，但刷新列表失败：${error.value}`
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}

async function handleRun(entry: CapabilityEntry, op: 'TRIAL' | 'EXECUTE') {
  if (busy.value || !session.value) return
  clearStatus()
  const targetStore = entry.storeId
  const targetObject = objectId.value.trim()
  const targetWorkspace = entry.workspace
  if (!isUuid(targetStore) || !isUuid(targetObject)) {
    error.value = '执行需要合法的 storeId 和 objectId UUID。'
    return
  }
  const rev = Number(evidenceRevision.value)
  if (!Number.isInteger(rev) || rev < 1) {
    error.value = '依据修订号（evidenceRevision）必须是正整数。'
    return
  }
  const sections = parseSectionsInput()
  if (!sections) return

  busy.value = true
  const controller = startController()
  const token = session.value.accessToken
  const myEpoch = sessionEpoch.value
  let runResult: ExecutionResultEntry
  try {
    const payload = {
      storeId: targetStore,
      workspace: targetWorkspace,
      objectId: targetObject,
      requestId: newRequestId(),
      evidenceRevision: rev,
      sections,
    }
    runResult = op === 'TRIAL'
      ? await trialCapability(token, entry.code, entry.version, payload, { signal: controller.signal })
      : await executeCapability(token, entry.code, entry.version, payload, { signal: controller.signal })
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      reportError(err)
    }
    finishController(controller)
    busy.value = false
    return
  }
  try {
    if (myEpoch !== sessionEpoch.value || !session.value) return
    const { committed } = await loadScopeData(token, targetStore, targetWorkspace, targetObject, controller.signal, myEpoch)
    if (committed) {
      lastExecution.value = runResult
      feedback.value = `${op === 'TRIAL' ? '试跑' : '执行'}完成：${runResult.status}（provider=${runResult.resolvedProvider}，扣减 ${runResult.unitsCharged} 单位）。`
    }
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      clearQueryResults()
      reportError(err)
      if (error.value) error.value = `运行已完成（${runResult.status}），但刷新列表失败：${error.value}`
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}

async function handleTransition(entry: CapabilityEntry, transition: 'ACTIVATE' | 'RETIRE') {
  if (busy.value || !session.value) return
  clearStatus()
  const targetStore = entry.storeId
  const targetObject = objectId.value.trim()
  const targetWorkspace = entry.workspace
  if (!isUuid(targetStore) || !isUuid(targetObject)) {
    error.value = '状态变更需要合法的 storeId 和 objectId UUID。'
    return
  }
  busy.value = true
  const controller = startController()
  const token = session.value.accessToken
  const myEpoch = sessionEpoch.value
  try {
    const scope = { storeId: targetStore, workspace: targetWorkspace, objectId: targetObject }
    if (transition === 'ACTIVATE') {
      await activateCapability(token, entry.code, entry.version, scope, { signal: controller.signal })
    } else {
      await retireCapability(token, entry.code, entry.version, scope, { signal: controller.signal })
    }
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      reportError(err)
    }
    finishController(controller)
    busy.value = false
    return
  }
  try {
    if (myEpoch !== sessionEpoch.value || !session.value) return
    const { committed } = await loadScopeData(token, targetStore, targetWorkspace, targetObject, controller.signal, myEpoch)
    if (committed) {
      feedback.value = transition === 'ACTIVATE'
        ? `能力 ${entry.code}@${entry.version} 已复核权限与依据并激活（ACTIVE）。`
        : `能力 ${entry.code}@${entry.version} 已退场（RETIRED）。`
    }
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      clearQueryResults()
      reportError(err)
      if (error.value) error.value = `状态变更已提交，但刷新列表失败：${error.value}`
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}
</script>

<template>
  <div v-if="session" class="access-panel" aria-label="AI 能力目录与受控运行底座">
    <section class="access-card">
      <h2>AI 能力目录与受控运行底座（/api/v1/ai）</h2>
      <p class="access-hint">
        按店铺与业务域隔离版本生命周期（<code>DRAFT → TRIALED → ACTIVE → RETIRED</code>）；入模前自动按字段白名单裁剪并剥离敏感键，预算按单原子预占并写全量审计。
      </p>

      <div v-if="error" role="alert" class="access-alert">{{ error }}</div>
      <div v-if="feedback" role="status" class="access-ok">{{ feedback }}</div>

      <div class="access-grid">
        <label class="access-field">
          <span>店铺 UUID（storeId）</span>
          <input v-model="storeId" name="aiStoreId" :disabled="busy" placeholder="店铺 UUID" />
        </label>
        <label class="access-field">
          <span>业务域（workspace）</span>
          <select v-model="workspace" aria-label="AI 业务域" :disabled="busy">
            <option value="PRODUCT">PRODUCT（对应 SPEC_REVIEW）</option>
            <option value="CASE">CASE（对应 CUSTOMER_REPLY）</option>
          </select>
        </label>
        <label class="access-field">
          <span>对象 UUID（objectId）</span>
          <input v-model="objectId" name="aiObjectId" :disabled="busy" placeholder="业务对象 UUID" />
        </label>
        <label class="access-field">
          <span>能力编码（code）</span>
          <input v-model="code" name="aiCode" :disabled="busy" placeholder="spec.extract" />
        </label>
        <label class="access-field">
          <span>版本号（version）</span>
          <input v-model="version" name="aiVersion" :disabled="busy" placeholder="v1" />
        </label>
        <label class="access-field">
          <span>模型档位（tier）</span>
          <select v-model="tier" aria-label="模型档位" :disabled="busy">
            <option value="FAST">FAST（低延迟）</option>
            <option value="STANDARD">STANDARD（标准）</option>
            <option value="REASONING">REASONING（深度推理）</option>
          </select>
        </label>
        <label class="access-field">
          <span>执行驱动（providerMode）</span>
          <select v-model="providerMode" aria-label="执行驱动" :disabled="busy">
            <option value="FIXED_OFFLINE">FIXED_OFFLINE（离线合成对照）</option>
            <option value="OPENAI_COMPATIBLE">OPENAI_COMPATIBLE（外部兼容模型）</option>
          </select>
        </label>
        <label class="access-field">
          <span>单次预算上限（maxUnits）</span>
          <input v-model.number="maxUnits" type="number" min="1" max="100" name="aiMaxUnits" :disabled="busy" />
        </label>
        <div class="access-field access-field-full">
          <span>允许入模字段（allowedFields，用途自动绑定 {{ purpose }}）</span>
          <div class="access-checks">
            <label v-for="f in VALID_FIELDS" :key="f">
              <input type="checkbox" :checked="allowedFields.includes(f)" :disabled="busy" @change="toggleField(f)" />
              {{ f }}
            </label>
          </div>
        </div>
        <label class="access-field">
          <span>依据修订号（evidenceRevision）</span>
          <input v-model.number="evidenceRevision" type="number" min="1" name="aiEvidenceRevision" :disabled="busy" />
        </label>
        <label class="access-field access-field-full">
          <span>试跑 / 执行输入载荷（JSON，按字段分组）</span>
          <textarea v-model="sectionsJson" name="aiSectionsJson" rows="4" :disabled="busy"></textarea>
        </label>
      </div>

      <div class="access-actions">
        <button type="button" :disabled="busy" @click="refreshAiScope">查询能力目录与审计</button>
        <button type="button" class="primary" :disabled="busy" @click="handleRegisterDraft">登记能力草稿</button>
      </div>

      <p v-if="queriedScope" class="access-hint">
        当前范围：店铺 <code>{{ queriedScope.storeId }}</code> · {{ queriedScope.workspace }} · 对象 <code>{{ queriedScope.objectId }}</code>
      </p>

      <div v-if="lastExecution" class="access-ok" aria-label="最近一次运行结果">
        <strong>{{ lastExecution.operationMode }} · {{ lastExecution.capabilityCode }}@{{ lastExecution.capabilityVersion }}</strong>：
        状态 <code>{{ lastExecution.status }}</code>，驱动 <code>{{ lastExecution.resolvedProvider }}</code>，扣减 {{ lastExecution.unitsCharged }} 单位；
        <span v-if="lastExecution.prunedFields.length">已裁剪敏感/越权路径：<code>{{ lastExecution.prunedFields.join(', ') }}</code>；</span>
        <span v-if="lastExecution.outputText">输出：{{ lastExecution.outputText }}</span>
        <span v-else-if="lastExecution.fallbackReason">降级原因：{{ lastExecution.fallbackReason }}</span>
      </div>

      <table v-if="capabilities.length" class="access-table" aria-label="AI 能力版本列表">
        <thead>
          <tr>
            <th>能力 / 版本</th>
            <th>状态</th>
            <th>档位 / 驱动</th>
            <th>字段 / 预算</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="cap in capabilities" :key="cap.code + '@' + cap.version">
            <td><code>{{ cap.code }}@{{ cap.version }}</code></td>
            <td>{{ cap.status }}</td>
            <td>{{ cap.tier }} · {{ cap.providerMode }}</td>
            <td>{{ cap.allowedFields.join(', ') }} · {{ cap.maxUnits }}u</td>
            <td>
              <div class="access-row-actions">
                <button v-if="cap.status === 'DRAFT'" type="button" class="primary" :disabled="busy" @click="handleRun(cap, 'TRIAL')">试跑</button>
                <button v-if="cap.status === 'TRIALED'" type="button" class="primary" :disabled="busy" @click="handleTransition(cap, 'ACTIVATE')">激活</button>
                <button v-if="cap.status === 'ACTIVE'" type="button" class="primary" :disabled="busy" @click="handleRun(cap, 'EXECUTE')">执行</button>
                <button v-if="cap.status !== 'RETIRED'" type="button" class="danger" :disabled="busy" @click="handleTransition(cap, 'RETIRE')">退场</button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>

      <table v-if="audits.length" class="access-table" aria-label="AI 运行审计记录">
        <thead>
          <tr>
            <th>模式</th>
            <th>能力</th>
            <th>状态 / 驱动</th>
            <th>扣费 / 裁剪</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="a in audits" :key="a.auditId">
            <td>{{ a.operationMode }}</td>
            <td><code>{{ a.capabilityCode }}@{{ a.capabilityVersion }}</code></td>
            <td>{{ a.status }} · {{ a.resolvedProvider }}</td>
            <td>{{ a.unitsCharged }}u · {{ a.prunedFields.length ? a.prunedFields.join(', ') : '无' }}</td>
          </tr>
        </tbody>
      </table>
    </section>
  </div>
</template>

<style scoped src="./settings.css"></style>
