import { expect, it } from 'vitest'
import { writeNotice } from './useDesk'

const ticket = '/api/demo/cases/us/ticket'
const end = { action: 'END' }

it('美店沟通登记遇到状态冲突或已无办理资格时提示刷新并核对经办', () => {
  expect(writeNotice(409, ticket, end)).toContain('经办')
  expect(writeNotice(409, ticket, end)).toContain('请刷新')
  expect(writeNotice(403, ticket, end)).toContain('办理权限')
  expect(writeNotice(403, ticket, end)).toContain('请刷新')
})

it.each(['LINK', 'REVIEW'])('美店 %s 冲突提示刷新后核对供货时段', action => {
  expect(writeNotice(409, ticket, { action })).toContain('请刷新后核对供货时段')
  expect(writeNotice(403, ticket, { action })).toContain('当前授权')
})

it('无效输入、其他办理动作、同步冲突和其他模块保持原提示', () => {
  expect(writeNotice(400, ticket, end)).toContain('检查输入')
  expect(writeNotice(403, ticket, { action: 'CLAIM' })).toContain('核对当前授权')
  expect(writeNotice(409, ticket, { action: 'CLOSE' })).toContain('核对最新记录')
  expect(writeNotice(409, '/api/demo/cases/us/sync', {})).toContain('来源冲突')
  expect(writeNotice(409, '/api/demo/cases/ticket', end)).toContain('核对最新记录')
})
