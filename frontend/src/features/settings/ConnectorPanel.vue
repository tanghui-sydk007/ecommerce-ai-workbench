<script setup lang="ts">
import { onUnmounted, ref, watch } from 'vue'
import { ApiError, isUuid, type WorkspaceKind } from './accessApi'
import {
  ingestEnvelopes,
  isConnectionId,
  isSourceSystem,
  listConflicts,
  listConnections,
  listEnvelopes,
  registerConnection,
  updateConnectionStatus,
  type AdapterKind,
  type BatchIngestReportEntry,
  type ConflictEntry,
  type ConnectionEntry,
  type ConnectionStatus,
  type ConnectorScope,
  type StoredEnvelopeEntry,
} from './connectorApi'
import { clearFormalSession, formalSession, sessionEpoch } from './sessionStore'

const MAX_BATCH_SIZE = 500
const DEFAULT_ENVELOPES_JSON = JSON.stringify([
  {
    contractVersion: '1.0',
    recordType: 'catalog.lot',
    sourceSystem: 'odoo-sandbox',
    connectionId: 'odoo-sandbox-main',
    sourceEventId: 'lot-demo-001',
    sourceRevision: 'rev-1',
    observedAt: '2026-12-12T09:00:00+09:00',
    receivedAt: '2026-12-12T09:01:00+09:00',
    dataClass: 'SANDBOX',
    locator: 'odoo://stock.lot/lot-demo-001',
    payload: {
      variantRef: 'B',
      lotRef: 'LOT-202612-B1',
      specDigest: 'sha256:lot-demo-001',
      effectiveFrom: '2026-12-12T00:00:00Z',
      sourceDocumentRef: 'manual-lot-001',
    },
  },
], null, 2)

const session = formalSession
const busy = ref(false)
const error = ref('')
const feedback = ref('')

const storeId = ref('')
const workspace = ref<WorkspaceKind>('PRODUCT')
const objectId = ref('')

const connectionId = ref('odoo-sandbox-main')
const sourceSystem = ref('odoo-sandbox')
const adapterKind = ref<AdapterKind>('ODOO_SANDBOX')
const envelopesJson = ref(DEFAULT_ENVELOPES_JSON)

const connections = ref<ConnectionEntry[]>([])
const selectedConnectionId = ref('')
const envelopes = ref<StoredEnvelopeEntry[]>([])
const conflicts = ref<ConflictEntry[]>([])
const lastReport = ref<BatchIngestReportEntry | null>(null)
const queriedScope = ref<ConnectorScope | null>(null)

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
  connections.value = []
  selectedConnectionId.value = ''
  envelopes.value = []
  conflicts.value = []
  lastReport.value = null
  queriedScope.value = null
}

function resetForm() {
  storeId.value = ''
  workspace.value = 'PRODUCT'
  objectId.value = ''
  connectionId.value = 'odoo-sandbox-main'
  sourceSystem.value = 'odoo-sandbox'
  adapterKind.value = 'ODOO_SANDBOX'
  envelopesJson.value = DEFAULT_ENVELOPES_JSON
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
    error.value = '连接器操作失败，请重试。'
  }
}

function scopeMatchesCurrent(scope: ConnectorScope): boolean {
  return storeId.value.trim().toLowerCase() === scope.storeId.toLowerCase()
    && workspace.value === scope.workspace
    && objectId.value.trim().toLowerCase() === scope.objectId.toLowerCase()
}

function parseEnvelopesInput(): Record<string, unknown>[] | null {
  let parsed: unknown
  try {
    parsed = JSON.parse(envelopesJson.value)
  } catch {
    error.value = '批量入库内容必须是合法的 JSON 数组（每项为一条标准只读信封对象）。'
    return null
  }
  if (!Array.isArray(parsed) || parsed.length === 0) {
    error.value = '批量入库内容必须是非空的 JSON 数组。'
    return null
  }
  if (parsed.length > MAX_BATCH_SIZE) {
    error.value = `单次批量入库最多支持 ${MAX_BATCH_SIZE} 条信封。`
    return null
  }
  for (let i = 0; i < parsed.length; i += 1) {
    const item = parsed[i]
    if (!item || typeof item !== 'object' || Array.isArray(item)) {
      error.value = `第 ${i + 1} 条信封必须是 JSON 对象。`
      return null
    }
  }
  return parsed as Record<string, unknown>[]
}

async function loadConnectionsData(
  token: string,
  scope: ConnectorScope,
  signal: AbortSignal,
  expectedEpoch: number,
) {
  if (expectedEpoch !== sessionEpoch.value || session.value?.accessToken !== token) {
    return { committed: false, rows: [] as ConnectionEntry[] }
  }
  const myQuerySeq = ++querySeq
  const rows = await listConnections(token, scope, { signal })
  const stillActive = expectedEpoch === sessionEpoch.value
    && myQuerySeq === querySeq
    && session.value?.accessToken === token
    && scopeMatchesCurrent(scope)
  if (!stillActive) {
    return { committed: false, rows }
  }
  connections.value = rows
  queriedScope.value = { ...scope }
  if (selectedConnectionId.value && !rows.some(c => c.connectionId === selectedConnectionId.value)) {
    selectedConnectionId.value = ''
    envelopes.value = []
    conflicts.value = []
  }
  return { committed: true, rows }
}

async function loadConnectionDetailsData(
  token: string,
  scope: ConnectorScope,
  targetConnId: string,
  signal: AbortSignal,
  expectedEpoch: number,
) {
  if (expectedEpoch !== sessionEpoch.value || session.value?.accessToken !== token) {
    return { committed: false, envRows: [] as StoredEnvelopeEntry[], conflictRows: [] as ConflictEntry[] }
  }
  const myQuerySeq = ++querySeq
  const [envRows, conflictRows] = await Promise.all([
    listEnvelopes(token, scope, targetConnId, { signal }),
    listConflicts(token, scope, targetConnId, { signal }),
  ])
  const stillActive = expectedEpoch === sessionEpoch.value
    && myQuerySeq === querySeq
    && session.value?.accessToken === token
    && scopeMatchesCurrent(scope)
  if (!stillActive) {
    return { committed: false, envRows, conflictRows }
  }
  selectedConnectionId.value = targetConnId
  envelopes.value = envRows
  conflicts.value = conflictRows
  queriedScope.value = { ...scope }
  return { committed: true, envRows, conflictRows }
}

async function refreshConnections() {
  if (busy.value || !session.value) return
  clearStatus()
  const targetStore = storeId.value.trim()
  const targetObject = objectId.value.trim()
  const targetWorkspace = workspace.value
  if (!isUuid(targetStore) || !isUuid(targetObject)) {
    clearQueryResults()
    error.value = '查询连接器需要合法的店铺 UUID（storeId）和对象 UUID（objectId）。'
    return
  }
  busy.value = true
  const controller = startController()
  const myEpoch = sessionEpoch.value
  const scope: ConnectorScope = { storeId: targetStore, workspace: targetWorkspace, objectId: targetObject }
  try {
    const { committed, rows } = await loadConnectionsData(session.value.accessToken, scope, controller.signal, myEpoch)
    if (committed) {
      feedback.value = `已加载 ${rows.length} 个外部连接器配置。`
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

async function handleRegisterConnection() {
  if (busy.value || !session.value) return
  clearStatus()
  const targetStore = storeId.value.trim()
  const targetObject = objectId.value.trim()
  const targetWorkspace = workspace.value
  const connId = connectionId.value.trim()
  const source = sourceSystem.value.trim()
  if (!isUuid(targetStore) || !isUuid(targetObject)) {
    error.value = '注册连接器需要合法的 storeId 和 objectId UUID。'
    return
  }
  if (!isConnectionId(connId) || !isSourceSystem(source)) {
    error.value = '连接器编号需为 3-64 位字母数字/._-，来源系统需为小写字母开头的 2-64 位标识（如 odoo-sandbox）。'
    return
  }

  busy.value = true
  const controller = startController()
  const token = session.value.accessToken
  const myEpoch = sessionEpoch.value
  const scope: ConnectorScope = { storeId: targetStore, workspace: targetWorkspace, objectId: targetObject }
  try {
    await registerConnection(token, {
      ...scope,
      connectionId: connId,
      sourceSystem: source,
      adapterKind: adapterKind.value,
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
    const { committed } = await loadConnectionsData(token, scope, controller.signal, myEpoch)
    if (committed) {
      feedback.value = `已注册连接器 ${connId}（${adapterKind.value}，状态 ACTIVE）。`
    }
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      clearQueryResults()
      reportError(err)
      if (error.value) error.value = `连接器已注册，但刷新列表失败：${error.value}`
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}

async function handleStatusChange(entry: ConnectionEntry, status: ConnectionStatus) {
  if (busy.value || !session.value) return
  clearStatus()
  const targetStore = entry.storeId
  const targetObject = objectId.value.trim()
  const targetWorkspace = workspace.value
  if (!isUuid(targetStore) || !isUuid(targetObject)) {
    error.value = '更新连接器状态需要合法的 storeId 和 objectId UUID。'
    return
  }

  busy.value = true
  const controller = startController()
  const token = session.value.accessToken
  const myEpoch = sessionEpoch.value
  const scope: ConnectorScope = { storeId: targetStore, workspace: targetWorkspace, objectId: targetObject }
  try {
    await updateConnectionStatus(token, entry.connectionId, scope, status, { signal: controller.signal })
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
    const { committed } = await loadConnectionsData(token, scope, controller.signal, myEpoch)
    if (committed) {
      feedback.value = `连接器 ${entry.connectionId} 状态已更新为 ${status}。`
    }
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      clearQueryResults()
      reportError(err)
      if (error.value) error.value = `连接器状态已更新，但刷新列表失败：${error.value}`
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}

async function handleInspectConnection(entry: ConnectionEntry) {
  if (busy.value || !session.value) return
  clearStatus()
  const targetStore = entry.storeId
  const targetObject = objectId.value.trim()
  const targetWorkspace = workspace.value
  if (!isUuid(targetStore) || !isUuid(targetObject)) {
    error.value = '查看信封与冲突需要合法的 storeId 和 objectId UUID。'
    return
  }
  busy.value = true
  const controller = startController()
  const token = session.value.accessToken
  const myEpoch = sessionEpoch.value
  const scope: ConnectorScope = { storeId: targetStore, workspace: targetWorkspace, objectId: targetObject }
  try {
    const { committed, envRows, conflictRows } = await loadConnectionDetailsData(
      token,
      scope,
      entry.connectionId,
      controller.signal,
      myEpoch,
    )
    if (committed) {
      feedback.value = `连接器 ${entry.connectionId}：已入库 ${envRows.length} 条信封，冲突日志 ${conflictRows.length} 条。`
    }
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      reportError(err)
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}

async function handleIngestBatch() {
  if (busy.value || !session.value) return
  clearStatus()
  const targetStore = storeId.value.trim()
  const targetObject = objectId.value.trim()
  const targetWorkspace = workspace.value
  if (!isUuid(targetStore) || !isUuid(targetObject)) {
    error.value = '批量入库信封需要合法的 storeId 和 objectId UUID。'
    return
  }
  const items = parseEnvelopesInput()
  if (!items) return

  busy.value = true
  const controller = startController()
  const token = session.value.accessToken
  const myEpoch = sessionEpoch.value
  const scope: ConnectorScope = { storeId: targetStore, workspace: targetWorkspace, objectId: targetObject }
  let report: BatchIngestReportEntry
  try {
    report = await ingestEnvelopes(token, scope, items, { signal: controller.signal })
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      reportError(err)
    }
    finishController(controller)
    busy.value = false
    return
  }

  const targetInspectConn = selectedConnectionId.value
    || (typeof items[0]?.connectionId === 'string' ? items[0].connectionId.trim() : '')
  try {
    if (myEpoch !== sessionEpoch.value || !session.value) return
    const { committed, rows } = await loadConnectionsData(token, scope, controller.signal, myEpoch)
    if (!committed) return
    lastReport.value = report
    if (targetInspectConn && rows.some(c => c.connectionId === targetInspectConn)) {
      await loadConnectionDetailsData(token, scope, targetInspectConn, controller.signal, myEpoch)
    }
    if (myEpoch === sessionEpoch.value && session.value && scopeMatchesCurrent(scope)) {
      feedback.value = `批量入库完成：新增 ${report.accepted}、幂等去重 ${report.deduplicated}、修订冲突 ${report.conflicted}、拒绝 ${report.rejected}。`
    }
  } catch (err) {
    if (myEpoch === sessionEpoch.value) {
      clearQueryResults()
      reportError(err)
      if (error.value) error.value = `批量入库已完成（新增 ${report.accepted} / 冲突 ${report.conflicted} / 拒绝 ${report.rejected}），但刷新视图失败：${error.value}`
    }
  } finally {
    finishController(controller)
    busy.value = false
  }
}
</script>

<template>
  <div v-if="session" class="access-panel" aria-label="外部连接器与沙箱接入底座">
    <section class="access-card">
      <h2>外部连接器与沙箱接入底座（/api/v1/connectors）</h2>
      <p class="access-hint">
        按店铺隔离只读连接器（<code>ACTIVE / PAUSED / REVOKED</code>）；批量入库严格校验 v1.0 契约、阻断伪造租户/店铺键，并记录幂等去重与修订冲突，绝不静默覆盖。
      </p>

      <div v-if="error" role="alert" class="access-alert">{{ error }}</div>
      <div v-if="feedback" role="status" class="access-ok">{{ feedback }}</div>

      <div class="access-grid">
        <label class="access-field">
          <span>店铺 UUID（storeId）</span>
          <input v-model="storeId" name="connStoreId" :disabled="busy" placeholder="店铺 UUID" />
        </label>
        <label class="access-field">
          <span>业务域（workspace）</span>
          <select v-model="workspace" aria-label="连接器业务域" :disabled="busy">
            <option value="PRODUCT">PRODUCT</option>
            <option value="CASE">CASE</option>
          </select>
        </label>
        <label class="access-field">
          <span>对象 UUID（objectId）</span>
          <input v-model="objectId" name="connObjectId" :disabled="busy" placeholder="业务对象 UUID" />
        </label>
        <label class="access-field">
          <span>连接器编号（connectionId）</span>
          <input v-model="connectionId" name="connId" :disabled="busy" placeholder="odoo-sandbox-main" />
        </label>
        <label class="access-field">
          <span>来源系统（sourceSystem）</span>
          <input v-model="sourceSystem" name="connSourceSystem" :disabled="busy" placeholder="odoo-sandbox" />
        </label>
        <label class="access-field">
          <span>适配器类型（adapterKind）</span>
          <select v-model="adapterKind" aria-label="适配器类型" :disabled="busy">
            <option value="ODOO_SANDBOX">ODOO_SANDBOX（Odoo 沙箱只读）</option>
            <option value="FILE_IMPORT">FILE_IMPORT（离线文件导入）</option>
            <option value="STOREFRONT_SANDBOX">STOREFRONT_SANDBOX（店铺沙箱）</option>
            <option value="HELPDESK_SANDBOX">HELPDESK_SANDBOX（客服工单沙箱）</option>
          </select>
        </label>
        <label class="access-field access-field-full">
          <span>批量信封 JSON 数组（contract v1.0，支持 DEMO / TEST / LIVE / SANDBOX）</span>
          <textarea v-model="envelopesJson" name="connEnvelopesJson" rows="5" :disabled="busy"></textarea>
        </label>
      </div>

      <div class="access-actions">
        <button type="button" :disabled="busy" @click="refreshConnections">查询连接器</button>
        <button type="button" class="primary" :disabled="busy" @click="handleRegisterConnection">注册连接器</button>
        <button type="button" class="primary" :disabled="busy" @click="handleIngestBatch">批量入库信封</button>
      </div>

      <p v-if="queriedScope" class="access-hint">
        当前范围：店铺 <code>{{ queriedScope.storeId }}</code> · {{ queriedScope.workspace }} · 对象 <code>{{ queriedScope.objectId }}</code>
      </p>

      <div v-if="lastReport" class="access-ok" aria-label="最近一次批量入库结果">
        <strong>批量入库统计</strong>：
        新增 <code>{{ lastReport.accepted }}</code> ·
        幂等去重 <code>{{ lastReport.deduplicated }}</code> ·
        修订冲突 <code>{{ lastReport.conflicted }}</code> ·
        拒绝 <code>{{ lastReport.rejected }}</code>
        <template v-for="(item, idx) in lastReport.results" :key="idx">
          <template v-if="item.status === 'REJECTED'">
            <div v-for="(errItem, errIdx) in item.errors.slice(0, 1)" :key="errIdx">
              第 {{ idx + 1 }} 条被拒绝：<code>{{ errItem.code }}</code>（<code>{{ errItem.field }}</code>：{{ errItem.message }}）
            </div>
          </template>
        </template>
      </div>

      <table v-if="connections.length" class="access-table" aria-label="外部连接器列表">
        <thead>
          <tr>
            <th>连接器编号</th>
            <th>来源 / 适配器</th>
            <th>状态</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="conn in connections" :key="conn.connectionId">
            <td><code>{{ conn.connectionId }}</code></td>
            <td>{{ conn.sourceSystem }} · {{ conn.adapterKind }}</td>
            <td>{{ conn.status }}</td>
            <td>
              <div class="access-row-actions">
                <button type="button" :disabled="busy" @click="handleInspectConnection(conn)">查看信封与冲突</button>
                <button v-if="conn.status === 'ACTIVE'" type="button" :disabled="busy" @click="handleStatusChange(conn, 'PAUSED')">暂停</button>
                <button v-if="conn.status === 'PAUSED'" type="button" class="primary" :disabled="busy" @click="handleStatusChange(conn, 'ACTIVE')">恢复</button>
                <button v-if="conn.status !== 'REVOKED'" type="button" class="danger" :disabled="busy" @click="handleStatusChange(conn, 'REVOKED')">吊销</button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>

      <div v-if="selectedConnectionId" class="access-hint">
        已选连接器：<code>{{ selectedConnectionId }}</code>（已入库信封 {{ envelopes.length }} 条，冲突日志 {{ conflicts.length }} 条）
      </div>

      <table v-if="envelopes.length" class="access-table" aria-label="已入库信封列表">
        <thead>
          <tr>
            <th>记录类型</th>
            <th>事件 / 修订</th>
            <th>数据等级</th>
            <th>定位符</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="env in envelopes" :key="env.id">
            <td><code>{{ env.recordType }}</code></td>
            <td>{{ env.sourceEventId }} @ {{ env.sourceRevision }}</td>
            <td>{{ env.dataClass }}</td>
            <td><code>{{ env.locator }}</code></td>
          </tr>
        </tbody>
      </table>

      <table v-if="conflicts.length" class="access-table" aria-label="修订冲突日志">
        <thead>
          <tr>
            <th>记录类型</th>
            <th>事件 / 修订</th>
            <th>原摘要</th>
            <th>新摘要</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="cf in conflicts" :key="cf.id">
            <td><code>{{ cf.recordType }}</code></td>
            <td>{{ cf.sourceEventId }} @ {{ cf.sourceRevision }}</td>
            <td><code>{{ cf.existingDigest.slice(0, 12) }}</code></td>
            <td><code>{{ cf.incomingDigest.slice(0, 12) }}</code></td>
          </tr>
        </tbody>
      </table>
    </section>
  </div>
</template>

<style scoped src="./settings.css"></style>
