// Run with node --test prototype/fit.test.cjs after the frontend dependencies are installed.
const { test } = require('node:test')
const assert = require('node:assert/strict')
const { readFileSync } = require('node:fs')
const { createRequire } = require('node:module')
const { resolve, dirname } = require('node:path')
const { runInContext } = require('node:vm')
const { JSDOM } = createRequire(resolve(__dirname, '../frontend/package.json'))('jsdom')

function open(t, file) {
  const page = resolve(__dirname, file)
  const dom = new JSDOM(readFileSync(page, 'utf8'), {
    url: 'https://prototype.invalid/' + file, runScripts: 'outside-only',
  })
  t.after(() => dom.window.close())
  const run = source => runInContext(source, dom.getInternalVMContext())
  const dialog = dom.window.HTMLDialogElement.prototype
  dialog.showModal = function () { this.open = true }
  dialog.close = function () { this.open = false }
  dom.window.HTMLElement.prototype.scrollIntoView = () => {}
  dom.window.scrollTo = () => {}
  for (const script of dom.window.document.scripts) {
    const path = script.getAttribute('src')
    run(path ? readFileSync(resolve(dirname(page), path), 'utf8') : script.textContent)
  }
  return run
}

test('商品试问和客服待办从原始厚度得到相同的边界、换算和追问结论', t => {
  const product = open(t, 'index.html')
  const support = open(t, 'capabilities/index.html')
  product("s.fact='ok'; ask('B')")
  support("model.role='op'")
  const ask = product(`(value, unit) => {
    $('thick').value = value
    $('unit').value = unit
    answer()
    return $('answer').textContent
  }`)
  const assess = support("value => runSnapshot({...active('JP-117'),value}).outcome")
  for (const [value, unit, result, text] of [
    ['15', 'mm', '厚度符合', '仅厚度符合'],
    ['14.9999', 'mm', '超出范围', '低于下限'],
    ['35', 'mm', '厚度符合', '仅厚度符合'],
    ['35.1', 'mm', '超出范围', '超过上限'],
    ['3.5', 'cm', '厚度符合', '仅厚度符合'],
    ['3.5001', 'cm', '超出范围', '超过上限'],
    ['35', '', '需补证', '带单位'],
    ['32 / 35', 'mm', '需补证', '带单位'],
  ]) {
    const raw = (value + ' ' + unit).trim()
    const answer = ask(value, unit)
    assert.ok(answer.includes(text), raw + ' ' + answer)
    const outcome = assess(raw)
    assert.equal(outcome.state, result, raw)
    if (value === '3.5') assert.match(outcome.draft, /35 mm/)
  }
  assert.equal(support("runSnapshot(active('CS-204')).outcome.state"), '需补证')
  assert.equal(support('fitReplay().length'), 9)
  assert.ok(support('fitReplay().every(row => row.pass)'))
})

test('待办筛选标签和视图名称保留站点原文', t => {
  const run = open(t, 'index.html')
  const site = '甲 &amp; 乙 "A"'
  run("taskList('all'); act('filter')")
  run("value => $('shop').add(new Option(value, value, true, true))")(site)
  run("act('applyfilter')")
  const label = run("document.querySelector('.queueFilter [data-act=nofilter]').textContent")
  run("act('views'); act('addview')")
  assert.equal(run("$('newView').value"), '团队 · ' + site)
  assert.equal(label, site)
})

test('搜索和问 AI 重绘时保留输入的文字和符号', t => {
  const run = open(t, 'index.html')
  const text = 'A < B &amp; "C" > D'
  run("taskList('all')")
  run("value => { $('search').value = value; onQuery($('search')) }")(text)
  assert.equal(run("$('search').value"), text)
  run("act('assistant')")
  run("value => { $('askText').value = value; act('talk') }")(text)
  assert.equal(run("pop.querySelector('.bubble').textContent"), text)
})

test('客服试问按原文显示款式并保留换算结果', t => {
  const run = open(t, 'index.html')
  const model = '样例 &amp; 乙'
  run("ask('A')")
  run("value => $('ver').add(new Option(value, value, true, true))")(model)
  run("$('thick').value = '3.5'; answer()")
  assert.equal(run("$('answer').querySelector('b').textContent"), '3.5 cm = 35 mm')
  assert.equal(run("$('answer').querySelector('.tag').textContent"), model + ' 款 · 15–35 mm')
  assert.ok(run("$('answer').querySelector('small').textContent").startsWith(model + '1 说明书'))
  run("act('preset:A')")
  assert.match(run("$('answer').textContent"), /A 款支持 15–45 mm/)
})

test('同类查证技能改编号后复用评测与入口，运行和撤权仍按各自身份检查', t => {
  const run = open(t, 'capabilities/index.html')
  run("model.role='op'; page='inbox'; choose('JP-117')")
  run("const copy={...def(8),id:108,code:'another-fit'}; model.tools.push(copy); model.grants[1].push(copy.id)")
  assert.equal(run('businessChecks(copy,copy.rev).length'), run('fitReplay().length'))
  assert.equal(run("defaultCase(copy.id)"), 'fit')
  run('preflight(copy,current())')
  run('modal.querySelector("[data-a^=checkCase]").click()')
  assert.equal(run('model.runs[0].chain[0].id'), 108)
  assert.equal(run('model.runs[0].state'), '厚度符合')
  run('model.grants[1]=model.grants[1].filter(id=>id!==108)')
  run('keepReply(model.runs[0].id)')
  assert.equal(run('model.runs[0].adopted'), false)
  assert.equal(run('runSnapshot(current()).outcome.state'), '厚度符合')
  assert.ok(run('businessChecks(copy,copy.rev).some(row=>!row.pass)'))
  run('model.grants[1].push(copy.id); keepReply(model.runs[0].id)')
  assert.equal(run('model.saved[current().id].skillId'), 108)
  assert.match(run('resultFor(current())'), /待复核草稿/)
  run('model.grants[1]=model.grants[1].filter(id=>id!==108)')
  assert.match(run('resultFor(current())'), /重新核实/)
  // Only the copy is granted. Replaying the original would fail the normal cases.
  run('model.grants[1]=model.grants[1].filter(id=>id!==8); model.grants[1].push(copy.id)')
  run('viewRun(model.runs[0].id)')
  run('modal.querySelector("[data-a^=batchFor]").click()')
  assert.equal(run('focusTool().id'), 108)
  run('document.querySelector("[data-a=runBatch]").click()')
  assert.equal(run('lastBatch.id'), 108)
  assert.ok(run('lastBatch.results.every(row=>row.pass)'))
})

test('库存简报仍按实际候选版本评测，回放完成后保留原版本', t => {
  const run = open(t, 'capabilities/index.html')
  assert.equal(run('defaultCase(1)'), 'stock')
  assert.equal(run('defaultCase(9)'), 'stock')
  assert.equal(run('stockReplay().filter(row=>row.pass).length'), 0)
  assert.equal(run('businessChecks(def(1),def(1).draft).filter(row=>row.pass).length'), 2)
  assert.equal(run('stockReplay().filter(row=>row.pass).length'), 0)
})
