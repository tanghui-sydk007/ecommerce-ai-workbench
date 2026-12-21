'use strict';
const $=id=>document.getElementById(id),app=$('app'),modal=$('modal');
const esc=v=>String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))
const icon=n=>n?`<svg class="ico" aria-hidden="true"><use href="#i-${n}"/></svg>`:'';
const btn=(a,label,s='',i='',extra='')=>`<button type="button" class="${s}" data-a="${esc(a)}" ${extra}>${icon(i)}${label}</button>`
const sq=(a,i,t)=>btn(a,'','square',i,`aria-label="${t}" title="${t}"`),pill=(s,c='')=>`<span class="pill ${c}">${s}</span>`
const agent=(i,c='mint')=>`<span class="agent ${c}">${icon(i)}</span>`
const row=(s,c='')=>`<div class="row ${c}">${s}</div>`,stack=(s,c='')=>`<div class="stack ${c}">${s}</div>`
const tabs=(prefix,set,active,style='barline')=>`<div class="${style}">${set.map(([k,n])=>btn(prefix+':'+k,n,k===active?(style==='seg'?'on':'chosen'):'','',`aria-pressed="${k===active}"`)).join('')}</div>`
const field=(name,child)=>`<label class="field">${name}${child}</label>`
const select=(id,values,selected)=>`<select id="${id}">${Object.entries(values).map(([k,v])=>`<option value="${esc(k)}" ${k===selected?'selected':''}>${esc(v)}</option>`).join('')}</select>`
const input=(id,val='',max=32)=>`<input id="${id}" maxlength="${max}" value="${esc(val)}" autocomplete="off">`
const photo=`<div class="photo" role="img" aria-label="安装在桌板下的黑色金属理线架"><span class="caption">CABLE-01　/　B 款</span></div>`
const empty=(title,copy,action='')=>`<div class="empty">${icon('inbox')}<h3>${title}</h3><p>${copy}</p>${action}</div>`
let timer
function toast(s){$('toast').textContent=s;$('toast').className='up';clearTimeout(timer);timer=setTimeout(()=>$('toast').className='',3200)}
function pop(title,html,foot='',drawer=false){modal.className=drawer?'drawer':'';modal.innerHTML=`<div class="between dialoghead"><h2 id="dialogtitle">${title}</h2>${sq('close','x','关闭')}</div><div class="dialogbody stack">${html}</div>${foot?'<div class="row dialogfoot">'+foot+'</div>':''}`;if(!modal.open)modal.showModal();modal.scrollTop=0;const auto=modal.querySelector('[autofocus]');if(auto)auto.focus()}
const closePop=()=>modal.close()


const people={op:['林夏','运营主管'],cs:['陈默','客服'],qa:['周宁','审核员'],admin:['许嘉','能力管理员'],none:['访客','未授权']}
const markets={all:'全部店铺',us:'美国站',jp:'日本站'}
const records=[
['US-103','spec','美国站 B 款夹持上限变更','新批次从 35 mm 调整为 32 mm','us','op','待核对','10:30','git-compare-arrows','mint','新批说明书 B2 · 第 2 页','B2 批次适用于厚度 15–32 mm 的平直桌板，切换前订单须查实际批次。','B2 新批','32 mm','补齐美国站的切换依据，转审核员确认适用范围。'],
['CS-204','case','35 mm 的桌板能安装吗？','客户未提供实物批次，需要补证','us','cs','待补证','11:00','messages-square','blue','客户来信 · 第 1 封','I have a 35 mm thick desk. Will the B model fit? My package has not arrived yet.','桌板厚度','35 mm','先核实客户实际收到的批次，不能单凭下单时间作答。'],
['JP-024','image','日本站详情图仍标注 45 mm','图片与在售 B 款说明不一致','jp','op','待修正','12:00','image','yellow','日本站商品页 · 第 2 张图','天板の厚さ 15～45 mm 対応。图中仍在使用 A 款的旧上限。','B1 上限','35 mm','仅修正日站 B 款图 2，保留人工日文正文。'],
['US-109','copy','复核英文商品描述','确认新稿引用的规格与生效条件','us','qa','待复核','14:30','languages','purple','英文稿 EN-04 · 第 3 句','Fits flat desktops up to 35 mm thick. 尚未标注 B1 的适用批次。','B2 草稿','32 mm','等待新批范围确认。切换前不能覆盖当前在售文案。'],
['US-118','video','更新数字人讲解稿','第 2 段仍在引用旧批尺寸','us','op','待修订','16:00','clapperboard','blue','双语分镜 V3 · 00:16–00:24','The clamps fit desks up to 35 mm thick. 该片段仅适用于旧批 B1。','新批上限','32 mm','更新第 2 段引用，转交审核。视频制作服务尚未接入。'],
['JP-117','case','旧批订单的安装条件','已收到包装标签，需核对型号','jp','cs','待确认','17:30','headset','mint','客户来信 · 附件摘要','订单 JP-117，包装标签为 CABLE-01 B1。客户确认桌板平整，厚度 35 mm。','桌板厚度','35 mm','B1 厚度符合，仍需确认桌沿空间及承重。']
].map(([id,kind,title,desc,shop,owner,status,due,ico,tone,source,quote,label,value,next])=>({id,kind,title,desc,shop,owner,status,due,ico,tone,source,quote,label,value,next}))
const kinds={spec:'规格差异',image:'图片纠正',case:'客户来信',copy:'多语文案',video:'数字人脚本'}
const routes={home:['工作概览','layout-dashboard'],inbox:['我的待办','inbox'],goods:['商品与内容','package'],cases:['问题处理','messages-square'],tools:['能力目录','layout-grid'],agents:['助手配置','users-round'],release:['版本发布','workflow'],servers:['服务接入','layers'],export:['调试与评测','globe-lock'],logs:['运行监控','activity'],settings:['管理设置','settings']}
const business=['inbox','goods','cases'],center=['tools','servers','agents','export','release','logs']
const apps=['商品核对','客服查证','内容复核']
const clients=[
 {title:'商品核对',slug:'catalog-ops',icon:'package-search',tone:'mint',desc:'运营核对规格与库存',roles:['op','qa'],shops:['us','jp']},
 {title:'客服查证',slug:'support-agent',icon:'headset',tone:'blue',desc:'客服查单与回复前核实',roles:['cs','op'],shops:['us','jp']},
 {title:'内容复核',slug:'content-review',icon:'languages',tone:'purple',desc:'审核员核实文案引用',roles:['qa','op'],shops:['us','jp']},
 {title:'合作方',slug:'partner-app',icon:'globe',tone:'yellow',desc:'外部售后应用 · 只读',roles:['partner'],shops:['us']}
]
const profiles={cs:['陈默','客服','us'],op:['林夏','运营主管','all'],qa:['周宁','审核员','all'],partner:['渠道服务商','合作方','us'],none:['访客','未授权','none']}
const sources={
 inv:['库存查询','库存服务','GET /stock/summary','API','box','mint','sku','CABLE-01',{available:['可售数量',42],warehouse:['库位编码','US-W3'],inbound:['在途数量',18]},'按 SKU 查询可售库存。不能据此承诺送达时间。'],
 order:['订单摘要','订单服务','order.lookup','MCP','receipt','blue','orderNo','SO-24001',{batch:['实物批次','待补标签'],model:['商品款式','B 款'],state:['配送状态','运输中']},'核对指定订单行的商品款式和配送状态。'],
 spec:['商品规格核对','商品资料库','catalog.get_spec','MCP','package-search','mint','sku','CABLE-01',{model:['商品款式','B 款'],batch:['批次','B1 / B2'],limit:['夹持范围','15–35 / 15–32 mm']},'按款式及批次区分安装条件。'],
 policy:['政策检索','售后知识库','policy.search','MCP','book-open','purple','query','安装条件',{steps:['适用条款','批次未知时先补证'],origin:['原文位置','退换指引 `3']},'查询当前站点的售后政策与原文。'],
 ship:['物流追踪','发货服务','GET /shipments/status','API','ship','blue','shipmentNo','SH-24001',{state:['物流状态','运输中'],node:['最新节点','已交承运商'],date:['预计到达','尚未确认']},'查询承运商最近一次回执，不推断投递结果。'],
 media:['素材引用清单','内容服务','content.list_refs','MCP','image','purple','sku','CABLE-01',{copy:['文案版本','EN-04'],video:['分镜位置','第 2 段']},'汇总商品规格发生变化时需要检查的内容。'],
 bundle:['商品与库存联查','组合查询','catalog.get_spec + inventory.lookup','组合','workflow','mint','sku','CABLE-01',{model:['商品款式','B 款'],limit:['夹持范围','15–35 / 15–32 mm'],available:['可售数量',42]},'同一 SKU 组合查询规格和可售量，两项都需授权。'],
 note:['订单备注','订单服务','order.note','MCP','pencil','yellow','orderNo','SO-24001',{action:['操作','需要业务方审核']},'写操作样例。本原型只呈现审批边界，不能执行。']
}
const specFor=(type)=>{const [name,provider,operation,kind,ico,tone,arg,example,fields,desc]=sources[type]||assetDefs[type];return {name,provider,operation,kind,ico,tone,arg,example,fields,desc}}
function makeTool(id,type,code,roles,shops=['us','jp'],rev=1){
const s=specFor(type)
return {id,type,code,paused:false,seq:rev,rev:{v:rev,name:s.name,desc:s.desc,roles,shops,fields:Object.keys(s.fields),expose:true,confirm:false},history:[],draft:null,pilot:null}
}

const groups={
 tool:{title:'工具',en:'Tools',ico:'workflow',color:'mint',verb:'执行操作或查询数据',action:'模拟调用',list:'tools/list'},
 skill:{title:'技能',en:'Skills',ico:'layers',color:'purple',verb:'把查证步骤与所需能力组合为操作指引',action:'预览技能',list:'skills/list'},
 resource:{title:'资源',en:'Resources',ico:'book-open-text',color:'blue',verb:'按 URI 读取资料或使用资源模板',action:'读取样例',list:'resources/list'},
 prompt:{title:'提示词',en:'Prompts',ico:'messages-square',color:'yellow',verb:'用参数生成可复用的消息模板',action:'填入参数',list:'prompts/list'}
}
const isTool=t=>!Object.hasOwn(groups,t.type)||t.type==='tool'
const kind=t=>isTool(t)?'tool':t.type
const group=t=>groups[kind(t)]
const assetDefs=Object.fromEntries(['skill','resource','prompt'].map(k=>{const g=groups[k];return [k,[g.title,'海岬家居',g.list,g.en,g.ico,g.color,'sku','CABLE-01',{},g.verb]]}))
let channel='local',phase='any',serverTab='matrix'
function entry(id,type,code,name,desc,body,extra={}){
const {deps=[],uri='',roles=['cs','op'],shops=['us','jp'],v=1,expose=true,paused=false}=extra
return {id,type,code,seq:v,paused,rev:{v,name,desc,roles,shops,body,deps,uri,expose,confirm:false,fields:[]},draft:null,pilot:null,history:[]}
}
function assets(){return [
entry(8,'skill','fit-check','安装条件查证','客户询问能否安装时，先核对款式与批次，再按说明书起草答复。','1. 用 catalog.get_spec 查 SKU 对应的款式与批次。\n2. 对照安装说明核实厚度。若缺少实物标签，请客户补充照片，不承诺适配。\n3. 使用 fit-reply 整理回复，交给客服确认，不自动发送。',{v:2,deps:[{id:3,min:4},{id:10,min:1},{id:11,min:1}]}),
entry(10,'resource','install-manual','安装说明书','B 款理线架的安装条件与批次差异，供客服和运营核对。','CABLE-01 · B 款安装说明\n\nB1 批次适用桌板厚度 15–35 mm。\nB2 批次适用桌板厚度 15–32 mm。\n请以实物底部的批次标签为准。',{uri:'ops://catalog/CABLE-01/manual',roles:['op','qa','cs']}),
entry(11,'prompt','fit-reply','安装咨询回复','把查到的依据整理为指定语言的客服回复草稿。','请用{{language}}起草 {{sku}} 的安装咨询回复。区分已查证与待确认的条件。缺少批次时先索要实物标签照片，不承诺适配。不自动发送。',{v:3}),
entry(9,'skill','stock-brief','库存简报','汇总可售量。要求库存工具 v2 及以上，避免带出库位信息。','1. 调用 inventory.lookup 获取 SKU 可售量。\n2. 仅摘录可售量，不展示库位或在途数量。\n3. 未返回数据时标记待核实，不承诺到货时间。',{deps:[{id:1,min:2}]}),
entry(12,'resource','sku-guide','商品资料模板','根据 SKU 定位商品资料。当前只提供 CABLE-01 合成记录。','商品编号 CABLE-01\n名称 桌下理线架\n款式 B 款\n批次须按实物核对。',{uri:'ops://catalog/{sku}/brief',roles:['op','qa','cs']}),
entry(13,'prompt','avatar-copy','数字人讲解稿','将已核准的卖点整理为双语口播稿，供内容团队复核。','请用{{language}}为 {{sku}} 编写 20 秒分镜口播稿。只使用已核实的卖点，标注需要人工复核的说法。',{roles:['op','qa'],expose:false,paused:true})
]}
const templated=(t,v=t.rev||t.draft)=>t.type==='resource'&&v.uri.includes('{sku}')
const ident=(t,v=t.rev||t.draft)=>t.type==='skill'?'skill://'+t.code+'/SKILL.md':t.type==='resource'?v.uri:t.code
const manifest=(t,v)=>({name:t.code,description:v.desc})
const markdown=(t,v)=>'---\nname: '+t.code+'\ndescription: '+JSON.stringify(v.desc)+'\n---\n\n# '+v.name+'\n\n'+v.body+'\n'+(v.deps.length?'\n## 工作台依赖\n'+v.deps.map(d=>'- '+def(d.id).code+' (>= v'+d.min+')').join('\n')+'\n':'')
const argsOf=v=>Array.from(new Set(Array.from(v.body.matchAll(/\{\{([A-Za-z][A-Za-z0-9_-]*)\}\}/g),x=>x[1])))
const defaults=k=>k==='sku'?'CABLE-01':k==='language'?'简体中文':'示例内容'
const fillPrompt=(v,params)=>v.body.replace(/\{\{([A-Za-z][A-Za-z0-9_-]*)\}\}/g,(_,k)=>params[k])
function artifact(t,e,m=where,cross=false,params=null){
if(!e.allowed)return {ok:false,reason:e.reason}
if(cross)return {ok:false,reason:'记录不在当前店铺范围，已拦截'}
const v=e.v
if(t.type==='skill')return {ok:true,data:{name:t.code,version:ver(v),requires:v.deps.map(d=>def(d.id).code+' ≥ v'+d.min),steps:v.body}}
if(t.type==='resource'){
const sku=params?.sku??'CABLE-01'
if(templated(t,v)&&sku!=='CABLE-01')return {ok:false,reason:'当前范围没有匹配的 SKU'}
return {ok:true,data:{contents:[{uri:v.uri.replace('{sku}',sku),mimeType:'text/plain',text:v.body}]}}
}
const keys=argsOf(v)
params??=Object.fromEntries(keys.map(k=>[k,defaults(k)]))
if(keys.some(k=>!params[k]?.trim()))return {ok:false,reason:'请填写全部模板参数'}
return {ok:true,data:{messages:[{role:'user',content:{type:'text',text:fillPrompt(v,params)}}]}}
}



let activeRun=null,debugTab='eval',monitorTab='runs',pickedService='stock',lastBatch=null,approvalFilter='pending',caseView='fit',detailRun=null,proofTarget=null
function resetLab(){activeRun=null;debugTab='eval';monitorTab='runs';pickedService='stock';lastBatch=null;approvalFilter='pending';caseView='fit';detailRun=null;proofTarget=null}
// The catalogue owns the initial bindings. A skill's handler is independent of its grant ID.
const installation={skill:8,spec:3,manual:10,prompt:11}
const fitInputs=[installation.spec,installation.manual,installation.prompt]
const inventory={skill:9,tool:1}
function bindHandlers(m){
  // Also bind the built-ins in previously saved catalogues.
  for(const t of m.tools){
    if(t.id===installation.skill)t.handler='fit'
    if(t.id===inventory.skill)t.handler='stock'
  }
  return m
}
const isFitSkill=t=>t?.type==='skill'&&t.handler==='fit'
const isStockSkill=t=>t?.type==='skill'&&t.handler==='stock'
function setupLab(m){
const conn=(key,title,proto,types,owner,shops=['us','jp'])=>({key,title,proto,types,owner,shops,ref:'demo/'+key,state:'up',rev:1,last:'预置快照',tested:'尚未检查'})
m.connections=[conn('stock','库存服务','HTTP API',['inv'],'林夏'),conn('product','商品资料库','MCP',['spec'],'周宁'),conn('orders','订单服务','MCP',['order','note'],'陈默',['us']),conn('delivery','发货服务','HTTP API',['ship'],'林夏'),conn('help','售后知识库','MCP',['policy'],'陈默'),conn('creative','内容服务','MCP',['media'],'周宁')]
m.policies=clients.map((a,i)=>({engine:i===1?'language':'rules',fallback:'manual',max:6,budget:0,review:i!==3}))
m.runs=[];m.tickets=[];m.saved={};m.seq=0;m.generation=0
const find=i=>m.tools.find(x=>x.id===i)
Object.assign(find(installation.skill).rev,{scene:'case',guard:'缺少批次证据时先补证，不承诺适配。',bad:'客户只提供桌板厚度，未提供实物标签。'})
Object.assign(find(inventory.skill).rev,{scene:'any',guard:'只展示可售量，不展示库位。',bad:'没有可售量时要求人工查证。'})
find(installation.skill).rev.deps[0].needs=[{key:'model',type:'string'},{key:'batch',type:'string'},{key:'limit',type:'string'}]
find(inventory.skill).rev.deps[0].needs=[{key:'available',type:'number'}]
return m
}

function seed(){
 const a=makeTool(1,'inv','inventory.lookup',['op','cs'],['us','jp'],1)
 a.draft={...a.rev,v:2,fields:['available'],desc:'按 SKU 仅返回可售量，供客服和运营核实是否有货。',tested:false}
 a.seq=2
 const b=makeTool(2,'order','order.lookup',['cs','op'],['us'],3)
 const c=makeTool(3,'spec','catalog.get_spec',['op','qa','cs'],['us','jp'],4)
 const d=makeTool(4,'policy','policy.search',['op','cs','partner'],['us','jp'],2)
 const e=makeTool(5,'ship','shipment.track',['op','cs','partner'])
 const f=makeTool(6,'media','content.list_refs',['qa','op']);f.paused=true
 const g=makeTool(7,'note','order.note',['op'],['us'])
 return setupLab({extension:false,imports:{},tools:[...assets(),a,b,c,d,e,f,g],grants:[[1,3,9,10],[1,2,3,4,5,6,8,9,10,11,12],[3,6,10,12],[4,5]],restrictions:[],logs:[],changes:{},role:'op',site:'all'})
}

let model=bindHandlers(seed()),persistent=true
const key='workbench.lab.21'
try{if(localStorage.getItem(key))model=bindHandlers(JSON.parse(localStorage.getItem(key)))}catch(e){persistent=false}
const save=()=>{try{localStorage.setItem(key,JSON.stringify(model))}catch(e){persistent=false}}
let origin=null,priorQueue=null
function position(){return {page,rid,filter,step,pane,scenario,listing,section,scroll:document.querySelector('.qitems')?.scrollTop||0}}
function remember(){
if(!business.includes(page)&&page!=='home')return
origin=position()
try{sessionStorage.setItem(key+'.origin',JSON.stringify({...origin,actor:model.role,market:model.site}))}catch{}
}
function recall(){
if(origin)return origin
try{const x=JSON.parse(sessionStorage.getItem(key+'.origin'))
if(x&&x.actor===model.role&&x.market===model.site&&(!x.rid||active(x.rid)&&visible(active(x.rid)))&&(business.includes(x.page)||x.page==='home'))return x}catch{}
return null
}
function restore(x){if(!x||!staff())return goto('inbox');({page,rid,filter,step,pane,scenario,listing,section}=x);if(rid&&!current())chooseFirst();closePop();render();if(document.querySelector('.qitems'))document.querySelector('.qitems').scrollTop=x.scroll}
let layout='A',page='tools',rid='US-103',filter='all',step=1,pane='detail',listing=false,toolfilter='all',needle='',draft,validated=false,scenario='new',result=null,backPage='inbox'
const person=()=>people[model.role],admin=()=>['admin','op'].includes(model.role),staff=()=>['op','cs','qa'].includes(model.role)
const cs=r=>r.kind==='case',area=r=>cs(r)||r.kind==='image'?'cases':'goods'
const active=id=>records.find(r=>r.id===id)
const item=r=>({...r,...model.changes[r.id]})
const visible=r=>staff()&&(model.site==='all'||r.shop===model.site)&&(model.role!=='cs'||r.shop==='us')
const base=()=>records.filter(visible).map(item)
const list=()=>base().filter(r=>(page==='inbox'||area(r)===page)&&(filter==='all'||(filter==='mine'?r.owner===model.role:r.done)))
const current=()=>list().find(r=>r.id===rid)
const count=()=>base().filter(r=>!r.done).length
const chooseFirst=()=>{rid=list().find(r=>r.owner===model.role)?.id||list()[0]?.id||''}
const avatar=k=>`<span class="avatar">${people[k][0][0]}</span>`
const isCenter=()=>center.includes(page)

function frame(){
const shellLayout='A'
const lock=`<div class="row lockup"><span class="brandicon">${icon('origami')}</span>AI 运营工作台</div>`
const nav=k=>btn('page:'+k,(k==='logs'&&model.role==='qa'?'人工审批':routes[k][0])+(k==='inbox'&&staff()?`<span class="num end">${count()}</span>`:''),page===k?'active':'',routes[k][1])
const rail=`<aside class="rail">${lock}<div class="links"><div class="navgroup">工作空间</div>${nav('home')}${business.map(nav).join('')}<div class="navgroup strong">${btn('page:tools','AI 能力中心'+icon('chevron-right'),'','sparkles')}</div>${(admin()?center:model.role==='qa'?['tools','logs']:['tools']).map(nav).join('')}</div><div class="bottom">${nav('settings')}${btn('guide','体验指南','','circle-help')}</div></aside>`
const top=`<header class="top"><div class="row">${btn('menu','','mobile navtoggle','menu','aria-label="打开导航"')}${shellLayout==='B'?lock:''}${shellLayout!=='B'?`<div class="row merchant muted">${icon('store')} 海岬家居 ${icon('chevron-right')}</div>`:''}${btn('shop',markets[model.site]+icon('chevron-down'),'store',shellLayout==='B'?'store':'')}</div>${shellLayout==='B'?`<nav class="routes">${['home',...business,'tools','settings'].map(n=>btn('page:'+n,n==='tools'?'AI 能力中心':routes[n][0],(page===n||n==='tools'&&isCenter())?'active':'')).join('')}</nav>`:''}<div class="row gap"><span class="localMark"><i class="dot"></i>本机演示</span>${btn('reset','<span>重置</span>','txt xs resetCenter','rotate-ccw','aria-label="重置本机演示"')}${btn('search','<span>搜索任务、SKU 或能力</span><kbd>Ctrl K</kbd>','search','search','aria-label="全局搜索"')}${btn('page:tools','<span class="hide">AI 能力</span>','light xs mobile','sparkles','aria-label="AI 能力中心"')}${btn('role',avatar(model.role)+`<span class="username">${person()[0]} · </span>${person()[1]}${icon('chevron-down')}`,'user','','aria-label="切换身份"')}</div></header>`
return `
<div class="shell A">${rail}${top}<main>${page==='settings'?settings():isCenter()?toolPage():businessPage()}</main></div>`
}
function queue(){
const rows=list(),title=routes[page][0]
return `<div class="queue"><div class="qtop stack tighten"><div class="between"><h2>${title}</h2>${sq('search','search','搜索记录')}</div>${tabs('filter',[['all','全部 '+base().filter(r=>page==='inbox'||area(r)===page).length],['mine','我负责'],['sent','已交接']],filter)}</div><div class="qitems">${rows.map(r=>btn('pick:'+r.id,`<div class="row">${agent(r.ico,r.tone)}<div class="grow"><h4>${r.title}</h4></div></div><p class="meta">${r.desc}</p><div class="meta">${pill(r.status,r.done?'mint':cs(r)?'blue':r.kind==='spec'?'yellow':'')}<span>${markets[r.shop]}</span><span class="end">${r.due}</span></div>`,'item '+(rid===r.id?'picked':''))).join('')||empty('当前筛选下没有记录','可以切换筛选条件。',btn('filter:all','显示全部','line'))}</div></div>`
}
const topic=r=>stack(`<div class="wrap"><h1>${r.title}</h1>${pill(r.status,r.done?'mint':'yellow')}</div><div class="meta">${row(avatar(r.owner)+people[r.owner][0],'mini')}<span>${markets[r.shop]} · CABLE-01</span><span>${icon('clock-3')} 今天 ${r.due} 前</span></div>`,'topic')
function crumb(r){return `<div class="between"><div class="crumb">${btn('queue',routes[page][0],'','arrow-left')} ${icon('chevron-right')}<span class="mono">${r.id}</span></div>${btn('proof:'+r.id,'查看原文','xs txt','files')}</div>`}
function evidence(r){
const old=r.kind==='image'?'45':'35'
return (cs(r)?stack(`<div class="callout stack tighten"><div class="between"><b>${icon('messages-square')}　客户来信</b>${pill(r.shop==='us'?'未确认批次':'已收到标签','blue')}</div><h3>“${r.quote}”</h3><div class="between"><span class="stamp">${r.id}　·　合成来信</span>${btn('proof:'+r.id,'查看原文','txt xs','book-open')}</div></div>`):`<div class="box product">${photo}<div class="content stack"><div class="between"><b>${r.kind==='spec'?'夹持厚度上限':'稿件中的尺寸'}</b>${pill('需复核','yellow')}</div><div class="value"><div><small>${r.kind==='spec'?'B1 当前批':'当前标注'}</small><div class="big">${old} <span>mm</span></div></div>${icon('move-right')}<div><small>${r.label}</small><div class="big green">${r.value.split(' ')[0]} <span>mm</span></div></div></div><p class="sm">${r.kind==='spec'?'新批上限降低 3 mm。美国站待切换，日本站仍沿用 B1。':r.desc+'。'}</p></div></div>`)+`<section class="stack tighten"><div class="between"><h3>核对依据</h3><div class="row mini"><small>2 份原文</small>${base().length>1?btn('pane:impact','同款关联 '+(base().length-1),'txt xs','link'):''}</div></div><div class="proof">${[1,0].map(i=>btn('proof:'+r.id+':'+i,`<b>${i?r.source:'B1 说明书 · 第 2 页'}</b><span class="end">${i?(cs(r)?'查看来信':r.kind==='image'?'45 mm':r.kind==='spec'?'15–32 mm':'35 mm'):'15–35 mm'}</span>${icon('chevron-right')}`,'',i?r.ico:'file-text')).join('')}</div></section>`
}
Object.assign(sources,model.imports||{})
let focusId=8,client=1,who='cs',where='us',bucket='all',query='',detailTab='summary',draftInput='',editing=null,labId=1,labOutput=null,logTab='all',draftClients=[],sourceType='inv'
const def=id=>model.tools.find(x=>x.id===Number(id))
const focusTool=()=>def(focusId)||model.tools[0]
const lastRev=t=>t.rev||t.draft
const revFor=(t,c=client)=>t.pilot===c?t.draft:t.rev
const stage=t=>t.paused?'已停用':t.pilot!==null?'灰度中':!t.rev?'待发布':t.draft?'有草稿':'已发布'
const toolIcon=t=>{const s=specFor(t.type);return agent(s.ico,s.tone)}
function evaluate(t,c=client,u=who,m=where,mcp=true,override=null){
const a=clients[c],p=profiles[u],v=override||revFor(t,c)
const rows=[
 ['助手获权',model.grants[c].includes(t.id),'未分配给当前调用方'],
 ['人员与身份',!!p&&a.roles.includes(u),'此身份不属于当前助手'],
 ['店铺范围',!!p&&(p[2]==='all'||p[2]===m)&&a.shops.includes(m),'人员或助手未获此店铺授权'],
 ['能力状态',!!v&&(!t.paused||!!override),t.paused?'能力已停用':'尚无生效版本'],
 ['版本范围',!!v&&v.roles.includes(u)&&v.shops.includes(m),'版本未授予此岗位或店铺'],
 ['个人限制',!model.restrictions.includes(u+':'+t.id),'此人的用权已收回'],
 ['开放方式',!mcp||!!v?.expose,'仅供工作台内使用'],
 ['风险动作',readOnly(t),'写入需独立审批，演示禁用']
]
const serviceError=connectionError(t,v,m);if(serviceError)rows.push(['来源服务',false,serviceError]);
if(t.type==='bundle')for(const id of [3,1]){const sub=def(id),ev=evaluate(sub,c,u,m,false),needed=(v?.fields||[]).filter(f=>id===1?f==='available':f!=='available');rows.push([sub.code,ev.allowed&&needed.every(f=>ev.v.fields.includes(f))&&!ev.v?.confirm,id===1?'库存依赖不可用、缺字段或需手动确认':'规格依赖不可用、缺字段或需手动确认'])}

if(t.type==='skill'){
 if(mcp)rows.push(['Skills over MCP',!!model.extension,'未启用 Skills over MCP 扩展'])
 for(const d of v?.deps||[]){
 const x=def(d.id),dep=x&&x.type!=='skill'?evaluate(x,c,u,m,mcp):null
const reason=dependencyError(d,dep);rows.push([esc(x?.code||'已移除')+' ≥ v'+d.min,!reason,reason])
 }
}

const fail=rows.find(r=>!r[1])
return {allowed:!fail,reason:fail?fail[2]:'允许',rows,v}
}
const forClient=c=>model.tools.filter(t=>model.grants[c].includes(t.id))
const purpose=r=>cs(r)?apps[1]:['video','copy','image'].includes(r.kind)?apps[2]:apps[0]
function project(t,c){const v=revFor(t,c)||lastRev(t);return {...t,version:v.v,name:v.name,on:!t.paused&&!!revFor(t,c),agent:apps[c],client:c,fields:v.fields}}
const queryTools=r=>{const c=apps.indexOf(purpose(r));return forClient(c).filter(isTool).filter(t=>admin()||evaluate(t,c,model.role,r.shop,false).allowed).map(t=>project(t,c))}
const usable=(t,role,shop,app)=>{const e=evaluate(t,apps.indexOf(app),role,shop,false);return e.allowed?'':e.reason}
const myTools=()=>model.tools.flatMap(t=>{
const c=admin()?client:clients.findIndex((a,i)=>(model.site==='all'?a.shops:[model.site]).some(m=>evaluate(t,i,model.role,m,false).allowed))
if(c===-1)return []
const v=revFor(t,c)||lastRev(t)
return [{...project(t,c),...(admin()?{}:{rev:v})}]
})
const tool=id=>myTools().find(t=>t.id===Number(id))
function resetStudio(){focusId=8;serverTab='services';resetLab();channel='local';phase='any';client=1;who='cs';where='us';bucket='all';query='';detailTab='summary';labId=1;labOutput=null;logTab='all';layout='A';result=null;editing=null}
function trace(t,v,action,detail,status='配置',audience=person()[0]){
model.logs.unshift({at:Date.now(),ticket:activeRun,stamp:new Date().toLocaleTimeString('zh-CN',{hour12:false}),id:t.id,name:t.code,version:v?.v,action,detail,status,audience})
model.logs=model.logs.slice(0,80);save()
}
const nameOf=t=>esc(lastRev(t).name)
const labelOf=t=>esc(t.code)
const makePill=t=>pill('<i class="dot"></i>'+stage(t),t.paused?'':t.pilot!==null?'purple':t.draft?'yellow':'mint')
const ver=v=>v?'v'+v.v:'未发布'
function sample(t,v,shop='us'){
const src=specFor(t.type)
return Object.fromEntries(v.fields.map(f=>[f,shop==='jp'?({available:17,warehouse:'JP-E2',inbound:4,batch:t.type==='order'?'B1':'B1 / B2'}[f]??src.fields[f][1]):src.fields[f][1]]))
}
function getVal(t,m=where){const e=specFor(t.type).example;return !t.type.startsWith('user')&&m==='jp'?e.replace('24001','24088'):e}
function simulate(t,ev,arg,m=where,probe=false){
if(!ev.allowed)return {ok:false,reason:ev.reason}
if(!arg.trim())return {ok:false,reason:'缺少必填参数'}
const record={shop:probe?(m==='us'?'jp':'us'):m};if(record.shop!==m)return {ok:false,reason:'记录不在当前店铺范围，已拦截'}
if(arg!==getVal(t,m))return {ok:false,reason:'当前范围内没有匹配样例'}
return {ok:true,data:sample(t,ev.v,m)}
}
function clientUsers(){return Object.fromEntries(Object.entries(profiles).map(([k,s])=>[k,s[0]+' · '+s[1]]))}


function assistant(r){
const tools=queryTools(r),ok=tools.filter(t=>!usable(t,model.role,r.shop,purpose(r)))
return `<div class="airow stack tighten"><div class="between smallWrap"><h4 class="green">${icon('sparkles')}　${purpose(r)}助手</h4>${btn('run:'+r.id,'选择工具试用','txt xs','play')}</div><p>${result&&result.id===r.id?esc(result.msg):ok.length?`可用工具　${ok.map(t=>esc(t.name)).join('、')}。只读模拟，结果供人工复核。`:'没有可用的授权工具。仍可查看原文，手动转交。'}</p>${businessSkills(r)}${resultFor(r)}</div>`
}

function businessSkills(r){
const c=apps.indexOf(purpose(r)),xs=subset('skill').filter(t=>applies(t,r,c)&&evaluate(t,c,model.role,r.shop,false).allowed)
const fallback=cs(r)&&!xs.some(isFitSkill)?notice('本次无法自动查证。请交由运营主管核实实物批次与说明书，确认前不要承诺适配。','circle-alert'):''
return fallback+(xs.length?'<div class="wrap row"><small>可用技能</small>'+xs.map(x=>btn('taskSkill:'+x.id,esc(revFor(x,c).name),'line xs','layers')).join('')+'</div>':'')
}
function customAction(a,k,t){
if(labAction(a,k,t)!==false)return
if(a==='taskSkill'){const x=def(k),r=current();if(r&&x?.type==='skill')preflight(x,r);return}
if(a==='caseDemo'){
const r=active('CS-204')
if(!r){toast('请切换到客服或运营主管，并选择美国站。');return}
closePop();page='inbox';filter='all';choose('CS-204');return
}
if(!admin())return false
switch(a){
case 'new':newPanel();return
case 'add':if(k==='tool')editTool();else editAsset(null,k);return
case 'saveAsset':saveAsset();return
case 'matrix':serverTab='services';goto('servers');return
case 'serverTab':serverTab=k;render();return
case 'extension':pop((model.extension?'关闭':'启用')+' Skills over MCP',`<p>${model.extension?'关闭后，客户端无法再通过技能扩展发现技能或读取文件。':'开启后，支持技能扩展的模拟客户端可发现已开放且全部依赖获权的技能。'}</p>${notice('不会改变工作台内授权，不发送请求，也不会执行指令。')}`,cancel()+btn('setExt',model.extension?'确认关闭':'确认启用','solid'));return
case 'setExt':model.extension=!model.extension;invalidate();trace({id:0,code:'Skills over MCP'},null,'技能扩展'+(model.extension?'启用':'关闭'),'作用于整个演示服务');closePop();render();toast('已更新模拟服务声明');return
case 'serviceInfo':pop('server/discover · 能力片段',json({capabilities:{tools:{},resources:{},prompts:{},...(model.extension?{extensions:{'io.modelcontextprotocol/skills':{}}}:{})}})+notice('仅展示模拟服务的能力字段。声明支持不代表已为当前身份授权。'));return
case 'channel':channel=k;render();return
case 'labKind':if(kind(t)!==k)focusId=subset(k)[0].id;debugTab='rpc';goto('export');return
case 'rpcAsset':case 'rpcRead':makeReply(t,a==='rpcRead');return
case 'preview':if(isTool(t)){debugTab='rpc';goto('export')}else preflight(t);return
case 'download':{
const v=lastRev(t),a=document.createElement('a')
a.href=URL.createObjectURL(new Blob([markdown(t,v)],{type:'text/markdown;charset=utf-8'}));a.download='SKILL.md';a.click();setTimeout(()=>URL.revokeObjectURL(a.href),8000)
trace(t,v,'导出文件','SKILL.md · 仅定义，不含凭据');return}
case 'bucket':phase='any';return false
case 'restricted':{const x=forClient(client).find(x=>!permitted(x).allowed);if(x){focusId=x.id;render();$('inspector')?.scrollIntoView({block:'nearest'})}return}
default:return false
}}
document.addEventListener('input',e=>{
if(e.target.id.startsWith('arg-')){
 if(modal.open&&$('assetResult'))$('assetResult').textContent='参数已变更，请更新预览。'
 else if($('rpcResult'))$('rpcResult').textContent='参数已变更，请重新请求。'
}})


function next(r){return `<div class="stack mini"><h4>${r.done?'交接备注':'下一步'}</h4><p>${esc(r.note||r.next)}</p></div>`}
function foot(r){return `<div class="foot"><span class="first">${r.done?'已交给 '+people[r.owner][0]+' · 仅本机演示':'仅内部处理，不发布、不发送'}</span><div class="row mini">${btn('history:'+r.id,'操作记录','line xs','history')}${r.done?btn('take:'+r.id,'接手处理','solid','user-round-check',r.owner!==model.role?'disabled title="请切到接手人身份"':''):btn('handoff:'+r.id,cs(r)?'转交补证':'提交复核','solid','user-round-plus')}</div></div>`}
function related(r){return stack(`<h3>同款关联事项</h3>${base().filter(q=>q.id!==r.id).map(q=>btn('jump:'+q.id,agent(q.ico,q.tone)+stack(`<b>${q.title}</b><small>${markets[q.shop]} · ${q.status}</small>`,'grow tight')+icon('chevron-right'),'lineitem')).join('')||'<p>暂无其他关联记录。</p>'}`,'mini')}
function scenarioView(r){
return stack(`<h3>适用范围预演</h3>${tabs('scene',[['new','美国站新批'],['jp','日本站'],['old','历史订单']],scenario,'seg')}<div class="callout stack tighten"><h3>${scenario==='new'?'B2 · 15–32 mm':scenario==='jp'?'B1 · 15–35 mm':'按实物批次判断'}</h3><p>${scenario==='new'?'假设新批已生效，35 mm 会超限。现有供货尚未切换。':scenario==='jp'?'日本站继续使用旧批范围，日文人工稿保持原样。':'已证明为 B1 时上限为 35 mm。没有批次证明时先补证。'}</p></div>${related(r)}`)
}
function track(r){return (r.history||[]).concat(['进入工作台，等待处理 · 合成样例']).map(x=>`<div class="flowline">${esc(x)}</div>`).join('')}



let section='all'
function workHome(){
const tasks=base()
const own=tasks.filter(r=>!r.done&&r.owner===model.role)
const focus=own[0]||tasks.find(r=>!r.done)
const quick=(a,iconName,tone,title,copy)=>btn(a,agent(iconName,tone)+stack(`<b>${title}</b><small>${copy}</small>`,'grow mini')+icon('chevron-right'),'lineitem w')
const intro=focus?`<div class="wrap green">${icon('sparkles')}<b>优先处理</b>${pill(markets[focus.shop],'mint')}</div><h1>${focus.title}</h1><p>${focus.desc}。${focus.due} 前处理。</p><div>${btn('jump:'+focus.id,'查看事项'+icon('arrow-right'),'solid')}</div>`:`<h1>${staff()?'当前范围内没有待处理事项':'当前身份没有业务权限'}</h1><div>${btn(admin()?'page:tools':'role',admin()?'管理 AI 工具':'切换身份','solid')}</div>`
return `<div class="work stack gap dashboard"><div class="between"><h1>工作概览</h1><small>${person()[0]} · ${person()[1]}</small></div><div class="harbor box stack tighten">${intro}</div><div class="dashcols"><div class="box pad stack tighten"><div class="between"><h3>今日待办</h3>${btn('page:inbox','查看全部 '+count()+icon('chevron-right'),'txt xs')}</div>${tasks.filter(t=>!t.done).map(t=>btn('jump:'+t.id,agent(t.ico,t.tone)+stack(`<b>${t.title}</b><small>${markets[t.shop]} · ${people[t.owner][0]} · ${t.due}</small>`,'grow tight')+pill(t.status,t.tone)+icon('chevron-right'),'lineitem w')).join('')||'<p>当前范围没有可显示的待办。</p>'}</div><div class="stack"><div class="box pad stack mini"><div class="between"><h3>AI 能力中心</h3>${pill('MCP','mint')}</div>${quick('page:tools','layout-grid','mint','能力工作区',admin()?'配置只读工具，测试岗位与店铺范围':'查看当前可用的查询工具')}${admin()?quick('page:export','globe-lock','purple','MCP 调试','模拟外部 Agent 发现和调用工具'):''}</div><div class="box pad stack mini"><h3>业务工作区</h3>${quick('page:goods','package','blue','商品与内容','商品依据、多语文案与数字人讲解')}${quick('page:cases','headset','yellow','问题处理','客户查证、交接和商品纠正')}</div></div></div></div>`
}
function hub(){
const goods=page==='goods',scope=base().filter(r=>area(r)===page)
const options=goods?[['all','全部'],['spec','规格资料'],['copy','多语文案'],['video','数字人脚本']]:[['all','全部'],['case','客服来信'],['image','页面纠正'],['sent','已交接']]
const rows=scope.filter(r=>section==='all'||(section==='sent'?r.done:r.kind===section))
const intro=goods?`<div class="box pad object"><div class="photo"></div><div class="stack mini"><h2>桌下理线架 · B 款</h2><small>CABLE-01　/　${markets[model.site]}</small><p>${model.site==='jp'?'日本站仍沿用 B1。核对图片中的安装条件。':'新旧批次并存，先核对适用范围，再判断哪些内容需要变更。'}</p></div></div>`:`<div class="box pad stack tighten"><h3>理线架 B 款 · 安装条件</h3><p>当前有 ${scope.filter(cs).length} 条客户来信，${scope.filter(r=>r.kind==='image').length} 处页面纠正。分别核实每个客户的批次，不合并客户答复。</p></div>`
return `<div class="work stack gap"><div class="between smallWrap"><h1>${routes[page][0]}</h1>${btn('search','搜索当前工作台','line','search')}</div>${intro}<div class="dashcols"><div class="box pad stack tighten">${tabs('section',options,section)}${rows.map(t=>btn('enter:'+t.id,agent(t.ico,t.tone)+stack(`<b>${t.title}</b><small>${t.id}　·　${markets[t.shop]}　·　${people[t.owner][0]}</small><p class="hint">${t.desc}</p>`,'grow tight')+pill(t.status,t.tone)+icon('chevron-right'),'lineitem w')).join('')||empty('当前范围没有匹配记录','换个分类或店铺查看。',btn('section:all','显示全部','line'))}</div><div class="stack"><div class="box pad stack tighten"><div class="between"><h3>${goods?'同款问题':'相关商品资料'}</h3>${icon('link')}</div>${base().filter(t=>area(t)!==page).map(t=>btn('cross:'+t.id,stack(`<b>${t.title}</b><small>${markets[t.shop]} · ${kinds[t.kind]}</small>`,'grow mini')+icon('chevron-right'),'lineitem')).join('')||'<small>当前范围没有关联记录。</small>'}</div><div class="box pad stack tighten"><h3 class="green">${icon('sparkles')}　业务助手</h3><p class="hint">${goods?'资料核对或内容复核':'客服查证或页面纠正'}会按当前记录和岗位匹配工具。可先查看目录，实际模拟请打开一条事项。</p>${btn('page:tools','查看 AI 能力中心','light','layout-grid')}</div></div></div></div>`
}

function businessPage(){
if(page==='home')return workHome()
if(!staff())return empty('暂时无法查看业务记录','当前身份没有店铺数据权限。切换演示身份，或查看可用的设置。',btn('role','切换身份','line'))
if(['goods','cases'].includes(page)&&!rid)return hub()
const r=current()
if(!r&&rid)return empty('当前范围无法打开这条记录','请检查店铺和岗位权限。',btn('page:inbox','返回我的待办','line'))
if(!r)return `<div class='work narrow'><div class='box'>${queue()}</div></div>`
return `<div class="duo ${listing?'listing':''}">${queue()}<section class="summary"><div class="reader stack">${crumb(r)}${topic(r)}${tabs('pane',[['detail','处理详情'],['impact','影响范围'],['history','操作记录']],pane)}${pane==='detail'?evidence(r)+assistant(r)+next(r):pane==='impact'?scenarioView(r):track(r)}${foot(r)}</div></section></div>`
}
function settings(){return `<div class="work stack narrow"><h1>管理设置</h1><div class="box pad stack"><h3>海岬家居 · 演示空间</h3>${[['role','当前身份',person().join(' · ')],['shop','店铺范围',staff()?markets[model.site]:'无业务权限'],['page:tools','AI 能力中心',admin()?'管理能力与助手授权':'查看本人可用能力'],['state','系统状态','原型与正式应用独立'],['guide','体验说明','查看演示路径'],['reset','重置本机演示','恢复初始数据']].map(([a,l,s])=>btn(a,`<b class="grow">${l}</b><span class="muted">${s}</span>${icon('chevron-right')}`,'lineitem')).join('')}</div></div>`}
const panel=(s,cls='')=>`<section class="panel ${cls}">${s}</section>`
const pad=(s,c='')=>stack(s,'pad18 '+c)
const notice=(s,i='info')=>`<div class="legal">${icon(i)}${s}</div>`
const pair=items=>`<div class="pairs">${items.map(([l,x])=>`<span>${l}</span><div>${x}</div>`).join('')}</div>`
const across=(s,c='')=>`<div class="between ${c}">${s}</div>`
const buttons=s=>`<div class="actionstrip">${s}</div>`
const head=(s,extra='')=>`<div class="panelHead"><h2>${s}</h2>${extra}</div>`
const tone=t=>row(toolIcon(t)+stack(`<strong>${nameOf(t)}</strong><span class="mono">${labelOf(t)}</span>`,'grow tight'),'grow')
const readOnly=t=>t.type!=='note'&&(!/^user[0-9]/.test(t.type)||sources[t.type]?.[10]==='read')
const selectedAccounts=t=>clients.filter((x,i)=>model.grants[i].includes(t.id))
const accounts=t=>selectedAccounts(t).map(x=>x.title).join('、')||'尚未分配'
const titleBlock=(title,sub,bt='')=>`<div class="headline"><div class="stack hero"><h1>${title}</h1><div class="meta">${sub}</div></div>${buttons(bt)}</div>`
const chooseTool=(key='chooseTool',id=focusId,items=model.tools)=>`<label class="row mini">${select(key,Object.fromEntries(items.map(t=>[t.id,lastRev(t).name])),String(id))}</label>`
const userLine=()=>`<div class="wrap findline appScope"><label>模拟身份 ${select('who',clientUsers(),who)}</label><label>模拟店铺 ${select('where',{us:'美国站',jp:'日本站'},where)}</label></div>`
const appLine=()=>`<div class="chooser">${clients.map((c,i)=>btn('client:'+i,agent(c.icon,c.tone)+stack(`<b>${c.title}${i===3?'应用':'助手'}</b><small>${forClient(i).length} 项已分配</small>`,'grow tight')+(i===client?'<span class="check">'+icon('circle-check')+'</span>':''),i===client?'ch':'','',`aria-pressed="${i===client}"`)).join('')}</div>`
function compareFields(t){
if(!isTool(t))return compareAsset(t)
const a=t.rev,b=t.draft||t.history.at(-1),s=specFor(t.type)
if(!b)return notice('目前只有一个版本。')
const before=t.draft?a:b,after=t.draft?b:a,prev=before?.fields||[],next=after.fields
return `<div class="difflist"><div>返回字段</div><div>${ver(before)} ${t.draft?'现行':'上一版'}</div><div>${ver(after)} ${t.draft?'候选':'现行'}</div>${Object.entries(s.fields).filter(([k])=>prev.includes(k)||next.includes(k)).map(([k,[name]])=>`<div>${name}</div><div>${prev.includes(k)?'返回':'无'}</div><div class="${!next.includes(k)?'lost':'green'}">${next.includes(k)?prev.includes(k)?'保留':'新增':'移除'}</div>`).join('')}</div>`
}
const versionInfo=(t,v)=>v&&!isTool(t)?assetInfo(t,v):v?pair([['输入参数','<code>'+specFor(t.type).arg+'</code> · '+(v.confirm?'人工确认':'当前记录')],['返回字段',v.fields.map(f=>specFor(t.type).fields[f][0]).join('、')],['允许岗位',v.roles.map(k=>profiles[k][1]).join('、')],['允许店铺',v.shops.map(k=>markets[k]).join('、')],['使用方式',v.expose?'工作台与 MCP 客户端':'仅工作台内使用']]):notice('还没有生效版本。')

const explain=(t,v)=>isTool(t)?v.fields.map(f=>specFor(t.type).fields[f][0]).join('、'):t.type==='skill'?v.deps.length+' 项依赖 · SKILL.md':t.type==='prompt'?argsOf(v).length+' 个参数 · 消息模板':templated(t,v)?'带参数的资源模板':'固定 URI · 纯文本'
const assetInfo=(t,v)=>pair([['内容',explain(t,v)],['岗位',v.roles.map(k=>profiles[k][1]).join('、')],['店铺',v.shops.map(k=>markets[k]).join('、')],['开放方式',v.expose?(t.type==='skill'&&!model.extension?'允许 MCP · 扩展未启用':'工作台与 MCP'):'仅工作台']])+`<details><summary>查看${t.type==='skill'?' SKILL.md':'正文'}</summary><pre>${esc(t.type==='skill'?markdown(t,v):v.body)}</pre></details>`
function compareAsset(t){
const a=t.draft?t.rev:t.history.at(-1),b=t.draft||t.rev
if(!a)return notice(t.draft?'首次发布，当前无可用版本。':'目前只有一个版本。')
const diffs=[['名称','name'],['用途','desc'],['正文','body'],['依赖','deps'],['允许岗位','roles'],['店铺范围','shops'],['MCP 开放','expose']].filter(([l,k])=>JSON.stringify(a[k])!==JSON.stringify(b[k]))
return stack('<b>'+ver(a)+' → '+ver(b)+'　'+(diffs.map(d=>d[0]).join('、')||'内容相同')+'</b>'+[a,b].map(v=>'<details><summary>'+ver(v)+' · '+esc(v.name)+'</summary>'+assetInfo(t,v)+'</details>').join(''),'mini')
}
function dependents(t){
const users=model.tools.filter(x=>x.type==='skill'&&(x.rev?.deps||[]).some(d=>d.id===t.id))
return users.length?stack('<h4>依赖这项能力的技能</h4>'+users.map(x=>btn('jumpTool:'+x.id,stack('<b>'+nameOf(x)+'</b><small>最低 v'+x.rev.deps.find(d=>d.id===t.id).min+'　·　'+(evaluate(x,client,who,where,false).allowed?'当前身份可用':'当前身份不可用')+'</small>','grow mini')+icon('chevron-right'),'lineitem w','layers')).join(''),'mini'):''
}
function dependencies(t,v){
return !v?.deps?.length?notice('独立指引，无额外能力依赖。'):stack(across('<h4>依赖检查</h4>'+pill(clients[client].title+' · '+profiles[who][1]+' · '+markets[where]))+'<div class="refset">'+v.deps.map(d=>{
const x=def(d.id),e=evaluate(x,client,who,where,false),issue=dependencyError(d,e),ok=!issue
return btn('jumpTool:'+x.id,toolIcon(x)+stack('<b>'+nameOf(x)+'</b><small>'+group(x).title+' · 需要 v'+d.min+(d.needs?.length?' · '+d.needs.map(f=>specFor(x.type).fields[f.key]?.[0]||f.key).join('、'):' 及以上')+'</small>','tight grow')+(ok?pill(ver(e.v)+' 可用','mint'):pill(!e.allowed?'受限':e.v.v<d.min?ver(e.v)+' 过低':'字段缺失','yellow'))+icon('chevron-right'),'lineitem w')
}).join('')+'</div>','mini')
}
const subset=k=>model.tools.filter(t=>k==='all'||kind(t)===k)
const matchingItems=()=>subset(bucket).filter(t=>(phase==='any'||phase==='live'&&t.rev&&!t.paused&&readOnly(t)||phase==='draft'&&!!t.draft||phase==='off'&&t.paused||phase==='idle'&&!selectedAccounts(t).length)&&[lastRev(t).name,t.code,ident(t),specFor(t.type).provider,group(t).en,group(t).title].join(' ').toLowerCase().includes(query.trim().toLowerCase()))
function kindStrip(mode='bucket'){
const list=Object.entries(groups)
if(mode==='bucket')list.unshift(['all',{title:'全部能力',en:'',ico:'layout-grid',color:'mint'}])
return '<div class="typeBar">'+list.map(([k,g])=>{const active=mode==='bucket'?bucket===k:kind(focusTool())===k
return btn(mode+':'+k,agent(g.ico,g.color)+stack('<b>'+g.title+'</b>'+(g.en?'<small>'+g.en+'</small>':'<small>All</small>'),'tight grow')+'<span class="total">'+(mode==='bucket'?subset(k).length:subset(k).filter(x=>evaluate(x).allowed).length+' 可见')+'</span>',active?'chosen':'','',`aria-pressed="${active}"`)
}).join('')+'</div>'
}
function listBadge(t){
if(!readOnly(t))return pill('审批受限','red')
if(t.type==='skill'&&t.rev&&!t.paused&&!t.draft&&selectedAccounts(t).length&&!clients.some((a,i)=>a.roles.some(u=>a.shops.some(m=>evaluate(t,i,u,m,false).allowed))))return pill('依赖受限','yellow')
return makePill(t)
}
function catalogRows(){
const ts=matchingItems()
return ts.length?`<div class="hgrid tt"><div>名称 / 标识</div><div>类型与版本</div><div>状态</div><div></div></div><div class="portalList">${ts.map(t=>btn('focus:'+t.id,tone(t)+stack('<span>'+(templated(t)?'资源模板':group(t).title)+' · '+(t.rev?ver(t.rev):'草稿')+'</span><small>'+(selectedAccounts(t).length?selectedAccounts(t).length+' 个调用方':'尚未分配')+'</small>','tight')+'<div>'+listBadge(t)+'</div>'+icon('chevron-right'),'hgrid '+(focusId===t.id?'ch':''),'','aria-controls="inspector" aria-pressed="'+(focusId===t.id)+'"')).join('')}</div>`:empty('没有匹配项','换一个关键词或状态。',btn('bucket:all','清除筛选','line'))
}
function redrawList(){
const ms=matchingItems()
if(ms.length&&!ms.some(t=>t.id===focusId)){focusId=ms[0].id;detailTab='summary'}
$('catalogRows').innerHTML=catalogRows();$('inspector').innerHTML=ms.length?inspector(focusTool()):''
if(ms.length)history.replaceState(null,'','#tools/'+focusId)
}
function inspector(t){
const s=specFor(t.type),v=lastRev(t),d=t.draft,e=evaluate(t,client,who,where,false),g=group(t)
const title=`<div class="detailHead kind-${kind(t)}">${btn('returnList','返回筛选结果','txt xs backResults','arrow-left')}${across(tone(t)+(readOnly(t)?makePill(t):pill('写入受限','red')))}<div class="inspectScope">模拟 · ${clients[client].title} / ${profiles[who][0]} / ${markets[where]}</div>${tabs('details',[['summary','概览'],['definition',t.type==='skill'?'SKILL.md':isTool(t)?'工具定义':'内容'],['version','版本'],['recent','活动']],detailTab)}</div>`
const actions=buttons(btn('edit',d?'编辑草稿':'新建版本','line xs','pencil',t.pilot!==null?'disabled title="先结束灰度"':'')+btn('work:C','版本发布','line xs','workflow')+btn('pause',t.paused?'恢复':'停用','txt xs','power',!t.rev?'disabled':''))
const parts=t.type==='skill'?dependencies(t,v):isTool(t)?pair([['来源',esc(s.provider)+' · '+s.kind],['参数',s.arg],['返回',explain(t,v)]]):t.type==='resource'?pair([['资源地址','<code>'+esc(v.uri)+'</code>'],['类型',templated(t)?'模板 · 需要 SKU':'固定资源']]):pair([['参数',argsOf(v).map(esc).join('、')||'无'],['消息角色','user']])
const card=`<div class="scopeCard ${e.allowed?'':'warn'}">${across('<b>'+'模拟 · '+clients[client].title+' · '+(e.allowed?'工作台可用':'工作台受限')+'</b>'+btn('work:B','检查授权','txt xs','arrow-right'))}<div class="mini">${e.allowed?profiles[who][0]+' · '+markets[where]+' · '+ver(e.v)+'　/　'+(evaluate(t).allowed?'MCP 可发现':esc(evaluate(t).reason)):esc(e.reason)}</div></div>`
const info=`<p>${esc(v.desc)}</p>${parts}${card}${readOnly(t)?buttons((isTool(t)?btn('debug','MCP 调试','solid','play'):btn(e.allowed?'preview':'work:B',e.allowed?g.action:'定位限制','solid',e.allowed?'play':'circle-alert')+btn('debug','MCP 调试','line','globe'))):locked()+requestDemo(t)}${d?btn('work:C','候选 '+ver(d)+' · '+(t.pilot!==null?'灰度中':d.tested?'已试跑':'待试跑')+icon('arrow-right'),'lineitem w gold','file-pen-line'):''}${pair([['已分配',accounts(t)],['MCP',t.type==='skill'?v.expose?(model.extension?'Skills 扩展已开启':'Skills 扩展关闭'):'仅工作台':v.expose?templated(t)?'resources/templates/list':g.list:'仅工作台']])}${assetExtras(t,v)}${dependents(t)}${readOnly(t)?actions:''}`
const definition=isTool(t)?'<code>'+esc(s.operation)+'</code>'+versionInfo(t,v):'<code>'+esc(ident(t,v))+'</code><pre>'+esc(t.type==='skill'?markdown(t,v):v.body)+'</pre>'+(t.type==='skill'?btn('download','导出 SKILL.md','line','download')+notice('导出定义供阅读。目标环境须另行配置依赖和权限。'):'')
return panel(title+pad(detailTab==='version'?versions(t):detailTab==='recent'?auditItems(t.id):detailTab==='definition'?definition:info,'inspectBody'))
}
function catalog(){
if(!matchingItems().some(t=>t.id===focusId)&&matchingItems().length){bucket='all';query='';phase='any'}
return kindStrip()+`<div class="flexgrid library">${panel(head('能力目录',`<div class="listFilters"><label class="find">${icon('search')}<input id="findTools" value="${esc(query)}" placeholder="名称、标识或 URI" aria-label="搜索能力"></label>${select('phase',{any:'全部状态',live:'已上线',draft:'有草稿',off:'已停用',idle:'未分配'},phase)}</div>`)+'<div id="catalogRows">'+catalogRows()+'</div>')}<div id="inspector" role="region" aria-label="能力详情" tabindex="-1">${matchingItems().length?inspector(focusTool()):''}</div></div>`
}


function locked(){return `<div class="note">此操作会改变订单。业务系统完成审批、重新核对权限和参数后才能执行。本地原型不提供执行入口。</div>`}

const permitted=t=>evaluate(t,client,who,where,channel==='mcp')
function diagnosis(t){
const e=permitted(t)
return panel(head('权限诊断',pill(e.allowed?'允许访问':'已拦截',e.allowed?'mint':'yellow'))+pad(`${tone(t)}<div class="checkScope ${e.allowed?'green':'warm'}">${esc(e.allowed?ver(e.v)+' · '+explain(t,e.v):e.reason)}</div><div>${e.rows.filter(([l])=>l!=='开放方式'||channel==='mcp').map(([l,ok,reason])=>`<div class="reason"><div class="row mini ${ok?'green':'warm'}">${icon(ok?'circle-check':'circle-alert')}<b>${l}</b></div><span>${ok?'通过':esc(reason)}</span></div>`).join('')}</div>${t.type==='skill'&&!model.extension?btn('openMatrix','设置 Skills over MCP','txt xs','settings-2'):''}${buttons((isTool(t)||channel==='mcp'?btn('debug','MCP 调试','solid','globe'):(e.allowed?btn('preview',group(t).action,'solid','play'):btn('assign','调整授权','solid','sliders-horizontal')))+btn('limit',model.restrictions.includes(who+':'+t.id)?'恢复个人用权':'收回个人用权','line','lock-keyhole',who==='none'?'disabled':''))}`,'tighten'))
}
function assistantConsole(){
const a=clients[client],n=forClient(client).length,allowed=model.tools.filter(t=>permitted(t).allowed).length
const items=model.tools.slice().sort((a,b)=>Number(model.grants[client].includes(b.id))-Number(model.grants[client].includes(a.id)))
return appLine()+agentBar()+`<div class="box pad18 stack tighten"><div class="between smallWrap">${userLine()}${tabs('channel',[['local','工作台内'],['mcp','MCP 客户端']],channel,'seg')}${btn('assign','调整授权','solid','sliders-horizontal')}</div><div class="hr"></div><div class="between smallWrap">${row(`<b>已分配 ${n}</b><i class="vline"></i><b class="green">实际可用 ${allowed}</b>${n>allowed?btn('restricted','定位受限 '+(n-allowed),'xs yellow','circle-alert'):'<span class="hint">无受限项</span>'}`)}<span class="hint">${a.slug} · 按当前身份、店铺与版本计算</span></div></div><div class="flexgrid bgrid">${panel(head('授权清单',btn('lab','检查 MCP 发现','txt xs','globe'))+'<div class="hgrid permission tt"><div>能力</div><div>已分配</div><div>实际权限</div><div></div></div><div class="portalList">'+items.map(t=>{const ev=permitted(t);return btn('focus:'+t.id,tone(t)+'<div>'+(model.grants[client].includes(t.id)?'已选':'未选')+'</div><div>'+ (ev.allowed?pill('可用 · '+ver(ev.v),'mint'):'<span class="hint">'+esc(ev.reason)+'</span>')+'</div>'+icon('chevron-right'),'hgrid permission '+(t.id===focusId?'ch':''))}).join('')+'</div>')}<div id="inspector">${diagnosis(focusTool())}</div></div>`
}



function versions(t){
const all=[t.draft,t.rev,...t.history,...(t.retired||[])].filter(Boolean).sort((a,b)=>b.v-a.v)
return stack(`${all.map(v=>`<div class="sheet">${across('<strong>'+ver(v)+' · '+esc(v.name)+'</strong>'+pill(v===t.rev?'现行':v===t.draft?t.pilot!==null?'灰度中':'候选':t.retired?.includes(v)?'已回滚':'历史',v===t.rev?'mint':''))}<p class="hint">${esc(v.desc)}</p>${versionInfo(t,v)}${v.deps?.length?'<small>'+v.deps.map(d=>def(d.id).code+' ≥ v'+d.min+' '+(d.needs||[]).map(n=>n.key).join(' / ')).join('，')+'</small>':''}</div>`).join('')}${controls(t)}`)
}
function controls(t){
if(!readOnly(t))return locked()
if(t.paused)return buttons(btn('pause','恢复能力','solid','power'))
const d=t.draft,pilot=t.pilot!==null
if(!d)return buttons(btn('edit','创建新版本','solid','plus')+(t.history.length?btn('rollback','回滚上一版','line','rotate-ccw'):''))
return buttons((!d.tested||!pilot?btn('test',d.stale?'重新试跑':'沙箱试跑','solid','play'):'')+(!pilot?btn('edit','编辑','line','pencil'):'')+(d.tested&&!pilot&&clients.some((_,i)=>matching(t,i))?btn('gray','灰度发布','line','users-round'):'')+(promotable(t)?btn('promote','全量发布',pilot?'solid':'line','check'):'')+(pilot?btn('ungray','撤回灰度','line','undo-2'):''))
}
const clientPick=()=>select('selectClient',Object.fromEntries(clients.map((x,i)=>[i,x.title])),String(client))
const scopePick=()=>`<div class="selection">${field('模拟调用方',clientPick())}${field('模拟身份',select('who',clientUsers(),who))}${field('店铺',select('where',{us:'美国站',jp:'日本站'},where))}</div>`
const labelScope=(on,via)=>on?via?'内部 + MCP':'仅内部':'不可用'
function impactTable(t){
const rows=scopeRows(t)
if(!rows.length)return notice('还没有预分配的调用方。请先调整助手配置。')
const loss=rows.filter(x=>x.lost.length).length
return stack(across('<h4>发布前 → 候选版本</h4>'+pill(loss?loss+' 项受影响':rows.length+' 个范围已核对',loss?'yellow':'mint'))+
'<div class="impact">'+rows.map(x=>`<div class="impactRow"><div>${clients[x.c].title} · ${profiles[x.u][1]}<small>${markets[x.m]}</small></div><span>${labelScope(x.before,x.beforeRpc)} → <b class="${x.lost.length?'warm':x.after?'green':''}">${labelScope(x.after,x.afterRpc)}</b></span>${x.lost.length?'<small class="warm">'+esc(x.lost.join('，'))+'</small>':''}</div>`).join('')+'</div>'+(loss?notice('受影响范围不能灰度。若有意收窄权限，请先调整授权，再试跑。','circle-alert'):''),'mini')
}
function releases(){
const t=focusTool(),v=t.rev,d=t.draft,idx=t.paused||!readOnly(t)?-1:!d?3:d.tested?2:1
const path=`<div class="path">${['定义草稿','沙箱试跑','灰度验证','全量发布'].map((l,i)=>row(`<span class="${idx>i?'done':idx===i?'now':''}">${idx>i?icon('check'):'0'+(i+1)}</span><b class="${idx<i?'muted':''}">${l}</b>`)).join('<i></i>')}</div>`
const audience=clients.map((a,i)=>model.grants[i].includes(t.id)?btn('seeAs:'+i,agent(a.icon,a.tone)+'<b class="grow">'+a.title+'</b>'+pill((t.pilot===i?'灰度 · ':'')+ver(revFor(t,i)),t.pilot===i?'purple':'')+icon('chevron-right'),'lineitem w'):'').join('')
const side=panel(head('发布操作',pill(t.paused?'已停用':d?.stale?'试跑失效':d?.tested?'试跑通过':d?'尚未通过':'无待发布变更',d?.tested?'mint':d?'yellow':''))+pad((d?scopePick():'')+controls(t)+(t.pilot!==null?notice('仅 '+clients[t.pilot].title+' 使用 '+ver(d)+'。撤回灰度可立即恢复现行版本。'):'')+buttons(btn('batchFor:'+t.id,'批量评测','txt xs','clipboard-list')+btn('work:B','检查授权','txt xs','users-round')),'tighten'))
return across(row(chooseTool()+makePill(t))+'<span class="mono">'+labelOf(t)+'　'+ver(v)+(d?' → '+ver(d):'')+'</span>','smallWrap')+path+`<div class="flexgrid release"><div class="stack">${panel(head('版本差异',btn('versions','版本记录','txt xs','history'))+pad(tone(t)+'<p>'+esc((d||v).desc)+'</p>'+compareFields(t)+dependents(t)+'<details><summary>查看完整范围</summary>'+versionInfo(t,d||v)+'</details>','tighten'))}${d?panel(head('沙箱结果')+pad(proofTrial(t,d))):''}</div><div class="stack">${side}${panel(head('发布范围',pill(selectedAccounts(t).length+' 个调用方'))+pad('<div>'+ (audience||'未分配')+'</div>'+(d?impactTable(t):notice('打开调用方查看其 MCP 可见范围。'))))}</div></div>`
}


















const json=x=>'<pre>'+esc(JSON.stringify(x,null,2))+'</pre>'
function rpcTool(t){
const s=specFor(t.type),v=evaluate(t).v
return {name:t.code,description:v.desc,inputSchema:{type:'object',properties:{[s.arg]:{type:'string'}},required:[s.arg],additionalProperties:false}}
}
function toolDebug(){
const t=focusTool(),s=specFor(t.type),e=evaluate(t),avail=model.tools.filter(x=>isTool(x)&&evaluate(x).allowed)
return `<div class="split"><div class="stack">${panel(head('发现工具 · tools/list',pill(avail.length+' 项可见','mint'))+pad(`<div>${avail.map(x=>btn('focus:'+x.id,tone(x)+pill(ver(revFor(x)),x===t?'mint':'')+icon('chevron-right'),'lineitem w')).join('')||'<p>当前身份可见清单为空。</p>'}</div><details><summary>展开 tools/list 响应</summary>${json({jsonrpc:'2.0',id:1,result:{tools:avail.map(rpcTool)}})}</details>`))}</div>
${panel(head('直接调用 · tools/call',pill('模拟请求','blue'))+pad(`${field('目标工具（可测试未授权直调）',select('chooseTool',Object.fromEntries(model.tools.filter(isTool).map(x=>[x.id,x.code])),String(focusId)))}${field(s.arg,input('param',getVal(t),60))}
<div class="checks"><label><input id="cross" type="checkbox">模拟记录来自另一家店铺</label></div>${e.v?.confirm?'<div class="checks"><label><input id="manual" type="checkbox">人工确认本次输入</label></div>':''}
${btn('call','模拟调用','solid','play')}<div id="rpcResult" class="stack tighten">${notice('发现与调用分开判断。未授权时不返回业务字段。')}</div>`))}</div>`

}
function sourcesPage(){
return `<div class="panel pad18 between smallWrap">${stack('<h3>接入你自己的工具</h3><small>导入一项 tools/list 定义和模拟返回。没有远端请求，也无需提供密钥。</small>','mini')}${btn('import','导入 MCP 定义','line','file-input')}</div><div class="sourceGrid">${Object.keys(sources).map(k=>{
const s=specFor(k)
return panel(pad(`${across(agent(s.ico,s.tone)+pill(s.kind,s.kind==='MCP'?'mint':'blue'))}<h3>${s.provider} · ${s.name}</h3><code>${s.operation}</code><p class="hint">${esc(s.desc)}</p><details><summary>查看输入与返回样例</summary>${json({input:{[s.arg]:s.example},output:Object.fromEntries(Object.entries(s.fields).map(([k,v])=>[k,v[1]]))})}</details>${k==='note'?locked():btn('source:'+k,k==='bundle'?'配置联查':'基于此来源创建工具','line','plus')}`))
}).join('')}</div>`
}
function auditItems(id){
const rows=model.logs.filter(l=>id?l.id===id:logTab==='all'||l.status===logTab)
return rows.length?rows.slice(0,id?4:80).map(l=>`<div class="stack mini sub"><div class="between wrap"><b>${esc(l.action)}　${esc(l.name)}${l.version?' · v'+l.version:''}</b>${pill(l.status,l.status==='拒绝'?'red':l.status==='允许'?'mint':'blue')}</div><p class="hint">${esc(l.detail)}</p><div class="between wrap"><small>${esc(l.audience)} · ${l.stamp}</small>${id?'':!l.id?btn('matrix','查看服务','txt xs','arrow-right'):btn('jumpTool:'+l.id,'查看能力','txt xs','arrow-right')}</div></div>`).join(''):empty('还没有匹配的记录','试跑或调整授权后，这里会出现可追查的本机事件。',btn('work:C','查看发布流程','line'))
}

function toolPage(){
const headText={tools:['AI 能力中心','维护可复用的工具、技能、资源与提示词'],agents:['助手配置','指定使用策略，检查不同人员和店铺的实际权限'],release:['版本发布','核对影响范围，按指定身份试跑后再发布'],servers:['服务接入','管理来源、同步差异和模型服务'],logs:['运行监控','按业务任务回查依据、版本、审批与用量'],export:['调试与评测','比较版本表现，按实际身份核验能力']}
if(!admin()&&model.role==='qa'&&page==='logs')return `<div class="studio stack">${titleBlock('人工审批','仅显示待复核的合成订单备注，不执行实际写入。')}${panel(pad(ticketList()))}</div>`
if(!admin())return `<div class="work stack">${titleBlock('我的可用能力','只显示当前身份在工作台可使用的内容。',btn('role','切换身份','line','users-round'))}${page==='tools'&&myTools().length?panel(myTools().map(t=>`<div class="sub stack mini">${tone(t)}<p>${group(t).title} · ${esc((t.rev||t.draft).desc)}</p></div>`).join('')):empty('当前身份无此权限','请切换运营主管或能力管理员查看配置。')}${btn('page:inbox','回到我的待办','line','arrow-left')}</div>`
const body=page==='servers'?serviceDesk():page==='export'?labPage():page==='logs'?monitorPage():page==='tools'?catalog():page==='agents'?assistantConsole():releases()
const bar=page==='tools'?(staff()?btn('back','返回业务','line','arrow-left'):'')+btn('guide','体验流程','line','circle-help')+btn('new','新建能力','solid','plus'):btn('work:A','能力目录','line','arrow-left')+(page==='servers'?btn('connectNew','接入服务','solid','plus'):page==='export'?btn('work:B','检查授权','line','users-round'):'')
return `<div class="studio stack">${titleBlock(...headText[page],bar)}${body}${notice('离线原型 · 合成数据 · '+(persistent?'变更仅保存在本浏览器。':'无法持久保存，仅本次会话有效。')+'不连接真实服务或店铺。','lock-keyhole')}</div>`
}
function matrixPage(){
const rows=[
['工具','Tools','tools/list · tools/call','已模拟','查询或执行动作。写入操作在本机锁定。','tool'],
['资源与模板','Resources','resources/list · resources/templates/list · resources/read','已模拟','查看固定 URI 或填入 SKU 读取商品资料。','resource'],
['提示词','Prompts','prompts/list · prompts/get','已模拟','填入参数，得到消息。不会发送给模型。','prompt'],
['技能扩展','Skills over MCP','skills/list · skills/get · resources/read',model.extension?'已模拟':'未启用','仅开放给支持扩展的获权客户端。内置技能可独立使用。','skill'],
['交互与补全','客户端交互','elicitation/create · completion/complete','未接入','需要客户端配合，用于补充信息或补全参数。'],
['订阅与通知','服务事件','subscriptions · notifications','未接入','留给资源变化、工具清单变化等通知。'],
['运行控制','协议工具','progress · cancellation · pagination','未接入','当前是同步小样例，无长任务或大列表。'],
['长任务与界面','可选扩展','Tasks · MCP Apps','未接入','以后按需支持异步处理与内嵌交互界面。']]
return (
panel(head('服务能力',btn('serviceInfo','查看能力声明','line xs','file-text'))+`<div class="svcRows">${rows.map(([n,en,method,state,desc,k])=>`<div class="svc"><div class="row">${agent(k?groups[k].ico:'layers',k?groups[k].color:'blue')}${stack('<b>'+n+'</b><small>'+en+'</small>','tight')}</div><div class="stack mini"><span class="mono">${method}</span><small>${desc}</small></div><div>${pill(state,state==='已模拟'?'mint':k?'yellow':'')}</div><div>${k==='skill'?(model.extension?btn('labKind:skill','调试','txt xs'):'')+btn('extension',model.extension?'关闭':'启用扩展','line xs',model.extension?'':'power'):k?btn('labKind:'+k,'调试','txt xs','arrow-right'):'—'}</div></div>`).join('')}</div>`)+notice('“已模拟”表示能在这里操作。未接入项只说明用途，不写入模拟服务的能力声明。'))
}


const checkboxes=(n,opts,checked)=>`<div class="checks">${Object.entries(opts).map(([k,l])=>`<label><input type="checkbox" name="${n}" value="${k}" ${checked.includes(k)?'checked':''}>${esc(l)}</label>`).join('')}</div>`
const vals=n=>Array.from(modal.querySelectorAll('input[name="'+n+'"]:checked')).map(x=>x.value)
const cancel=()=>btn('close','取消','line')
const message=msg=>{$('error').textContent=msg;$('error').scrollIntoView({block:'center'})}
function editTool(t,type='inv'){
const fresh=!t,id=fresh?Math.max(...model.tools.map(t=>t.id))+1:t.id
editing=fresh?makeTool(id,type,'local.'+type+'_'+id,['cs','op'],['us']):t
const d=editing.draft||editing.rev,s=specFor(editing.type),v=fresh?1:t.draft?.v||t.seq+1
pop(fresh?'自定义工具':'编辑草稿 · v'+v,`<div class="softbox stack mini">${fresh?across('<strong>选择工具来源</strong>'+btn('import','导入 MCP 定义','txt xs','file-input'))+field('',select('customSource',Object.fromEntries(Object.keys(sources).filter(k=>k!=='note').map(k=>[k,specFor(k).kind+' · '+specFor(k).name])),type)):tone(t)}<code>${s.operation}</code><small>${s.kind==='组合'?'两项查询共用当前 SKU，缺少任一依赖授权时拒绝联查。':'只使用合成接口，商家与店铺由当前身份确定。'}</small></div>
<div class="two">${field('显示名称',input('dname',d.name+(fresh?' · '+id:''),28))}${field('MCP 标识',fresh?input('dcode',editing.code,48):'<code>'+esc(t.code)+'</code>')}</div>
${field('工具描述',`<textarea id="ddesc" maxlength="150" rows="2">${esc(d.desc)}</textarea>`)}
${field('输入映射　'+s.arg,select('binding',{record:'从当前记录读取',confirm:'读取后人工确认'},d.confirm?'confirm':'record'))}
${stack('<h4>允许返回的字段</h4>'+checkboxes('fields',Object.fromEntries(Object.entries(s.fields).map(([k,[name]])=>[k,name===k?name:name+' · '+k])),d.fields),'mini')}
${stack('<h4>允许岗位</h4>'+checkboxes('roles',{cs:'客服',op:'运营主管',qa:'审核员',partner:'合作方'},d.roles),'mini')}
${stack('<h4>允许店铺</h4>'+checkboxes('shops',{us:'美国站',jp:'日本站'},d.shops),'mini')}
<div class="checks"><label><input type="checkbox" id="expose" ${!fresh&&d.expose?'checked':''}>允许获权客户端通过 MCP 发现和调用</label></div>
${fresh?stack('<h4>预分配给助手</h4>'+checkboxes('apps',Object.fromEntries(clients.map((a,i)=>[i,a.title])),[String(client)])+'<small>分配草稿不会立即生效。发布时重新检查人员和店铺范围。</small>','mini'):notice('保存后原试跑结果失效，正在使用的版本不变。')}
<div id="error" class="redink" role="alert"></div>`,cancel()+btn('saveDraft','保存草稿','solid','file-check'),true)
}
function saveDraft(){
const t=editing,fresh=!def(t.id),name=$('dname').value.trim(),desc=$('ddesc').value.trim(),code=fresh?$('dcode').value.trim():t.code
const fields=vals('fields'),roles=vals('roles'),shops=vals('shops')
if(!name||!desc||!fields.length||!roles.length||!shops.length)return message('请填写名称和描述，并至少选择一个返回字段、岗位和店铺。')
if(!/^[a-zA-Z][a-zA-Z0-9_.-]{0,47}$/.test(code)||model.tools.some(x=>x.id!==t.id&&x.code===code))return message('标识需唯一，用英文字母开头，允许数字、下划线、横线和点。')
if(fresh){if(t.type.startsWith('user')){model.imports??={};model.imports[t.type]=sources[t.type]}t.rev=null;t.seq=0;t.code=code;model.tools.unshift(t);for(const x of vals('apps'))model.grants[Number(x)].push(t.id)}
t.draft={v:t.draft?.v||++t.seq,name,desc,fields,roles,shops,expose:$('expose').checked,confirm:$('binding').value==='confirm',tested:false}
trace(t,t.draft,'保存草稿','需要重新试跑，现行版本保持不变。');focusId=t.id;query='';bucket='all';goto('release');toast('草稿已保存，尚未发布')
}
function assign(){
const c=clients[client]
pop('调整授权 · '+c.title,`<p>选择要分配给此应用的能力。分配范围与人员、店铺和版本取交集。</p>${model.tools.map(t=>`<label class="wcheck"><input type="checkbox" name="granted" value="${t.id}" ${model.grants[client].includes(t.id)?'checked':''} ${t.type==='note'?'disabled':''}>${tone(t)}${t.type==='note'?pill('审批受限','red'):makePill(t)}</label>`).join('')}<small id="delta">没有变更。此处不签发真实凭据。</small>`,cancel()+btn('apply','保存授权','solid','check','id="grantBtn" disabled'),true)
}
function changed(){const picks=vals('granted').map(Number);return model.tools.filter(t=>model.grants[client].includes(t.id)!==picks.includes(t.id))}

function withVersion(t,v,fn){
const rev=t.rev,pilot=t.pilot
try{t.rev=v;t.pilot=null;return fn()}finally{t.rev=rev;t.pilot=pilot}
}
const skillUsers=t=>model.tools.filter(x=>x.type==='skill'&&[x.rev,x.draft].some(v=>v?.deps?.some(d=>d.id===t.id)))
const isRelated=(t,id)=>t.id===id||t.type==='bundle'&&[1,3].includes(id)||[t.rev,t.draft].some(v=>v?.deps?.some(d=>d.id===id||def(d.id)?.type==='bundle'&&[1,3].includes(id)))
function scopeRows(t,d=t.draft){
if(!d)return []
const deps=skillUsers(t),all=[]
clients.forEach((a,c)=>{
if(!model.grants[c].includes(t.id))return
for(const u of a.roles)for(const m of a.shops){
if(profiles[u][2]!=='all'&&profiles[u][2]!==m)continue
const get=()=>{const ev=evaluate(t,c,u,m,false),pub=evaluate(t,c,u,m,true)
const users=deps.filter(x=>model.grants[c].includes(x.id)).map(x=>[x,evaluate(x,c,u,m,false),evaluate(x,c,u,m,true)])
return {ev,pub,users}}
const old=withVersion(t,t.rev,get),next=withVersion(t,d,get)
const lost=[]
if(old.ev.allowed&&!next.ev.allowed)lost.push(next.ev.reason)
if(old.pub.allowed&&!next.pub.allowed&&next.ev.allowed)lost.push('MCP · '+next.pub.reason)
for(const [x,e,ext] of next.users){
const prev=old.users.find(v=>v[0].id===x.id)
if((prev[1].allowed&&!e.allowed)||(prev[2].allowed&&!ext.allowed))lost.push(lastRev(x).name+' · '+(!e.allowed?e.reason:ext.reason))
else if(!e.allowed&&e.reason.includes('缺字段')&&next.ev.allowed)lost.push(lastRev(x).name+' · '+e.reason)
}
all.push({c,u,m,before:old.ev.allowed,after:next.ev.allowed,beforeRpc:old.pub.allowed,afterRpc:next.pub.allowed,lost,reason:next.ev.reason})
}
})
return all
}
const identity=(c,u,m)=>clients[c].title+' · '+profiles[u][0]+' · '+markets[m]
function actualTrial(t,d,c,u,m){
return withVersion(t,d,()=>{
const e=evaluate(t,c,u,m,false)
if(!e.allowed)return {ok:false,reason:e.reason}
const normal=isTool(t)?simulate(t,e,getVal(t,m),m):artifact(t,e,m)
const cross=isTool(t)?simulate(t,e,getVal(t,m),m,true):artifact(t,e,m,true)
return {ok:normal.ok&&!cross.ok,reason:normal.reason||'返回不符合预期',data:normal.data}
})
}
function trial(t){
const d=t.draft
if(!d||t.paused)return
const matrix=scopeRows(t),sel=actualTrial(t,d,client,who,where)
for(const row of matrix)if(row.after){
const test=actualTrial(t,d,row.c,row.u,row.m)
if(!test.ok)row.lost.push(test.reason)
}
const losses=matrix.filter(x=>x.c===client&&x.lost.length)
const examples=businessChecks(t,d)
const blockers=examples.filter(row=>!row.pass)
const why=!sel.ok?sel.reason:losses.length?losses[0].lost[0]:blockers.length?'业务样例未通过 · '+blockers[0].title:''
d.tested=!why;d.stale=false
d.proof={c:client,u:who,m:where,why,data:sel.ok?sel.data:null,items:matrix,examples,ts:clockText()}
trace(t,d,'沙箱试跑',identity(client,who,where)+' · '+(why||'正常记录通过，跨店已拒绝'),why?'拒绝':'允许')
render();pop(why?'试跑未通过':'两种样例均符合预期',proofTrial(t,d),btn('close','返回','line')+(why?btn('work:B','检查授权','solid'):t.pilot===null?btn('gray','选择灰度范围','solid','users-round'):''))
}
const testedScope=(t,c)=>!!t.draft?.tested&&t.draft.proof?.items.some(row=>row.c===c&&row.after)&&!t.draft.proof.items.some(row=>row.c===c&&row.lost.length)
const matching=(t,c)=>{if(t.paused||!testedScope(t,c))return false
const rows=scopeRows(t).filter(q=>q.c===c)
return rows.some(r=>r.after)&&rows.every(r=>!r.lost.length)}
function promotable(t){
if(!t.draft?.tested||t.paused)return false
const rows=scopeRows(t)
return rows.some(x=>x.after)&&rows.every(x=>!x.lost.length&&(!x.after||testedScope(t,x.c)))
}
function proofTrial(t,d){
const p=d.proof
if(!p||d.stale)return notice(d.stale?'范围或依赖已经改变，原试跑已失效。请重新试跑。':'尚未试跑。只检查当前选择的身份，另对已分配范围做变更对比。')
return stack(`<b class="${d.tested?'green':'warm'}">${icon(d.tested?'circle-check':'circle-alert')}　${d.tested?'获准样例':'未通过'} · ${identity(p.c,p.u,p.m)}</b><small>${p.ts} · 本机合成记录</small>${p.why?'<div class="note">'+esc(p.why)+'</div>':'<span>跨店记录 · 已拒绝</span><details><summary>查看模拟返回</summary>'+json(p.data)+'</details>'}${p.examples?.length?miniEval(p.examples):''}`,'mini')
}




















function ask(t,a){
const opts={gray:['灰度发布','指定一个调用方使用候选版本，其余调用方不变。'],ungray:['撤回灰度','灰度调用方恢复原版本，保留现有草稿。'],promote:['全量发布','所有已分配的助手切换到候选版本。仍按当前权限判断。'],rollback:['回滚上一版','恢复上一个已发布的定义。当前授权和个人限制保持不变。'],pause:[t.paused?'恢复能力':'停用能力',t.paused?'恢复能力后按当前范围重新检查权限。':'所有助手立即失去这项能力，依赖它的技能或联查也将受影响。'],limit:[model.restrictions.includes(who+':'+t.id)?'恢复个人用权':'收回个人用权',profiles[who][0]+' 在所有助手中的这项个人限制将同时更新。']}
const [title,msg]=opts[a]
const eligible=t.draft?clients.map((c,i)=>i).filter(i=>matching(t,i)):[]
const target=a==='rollback'?t.history.at(-1):a==='ungray'?t.rev:t.draft
const blocked=a==='promote'?!promotable(t):a==='gray'?!eligible.length:a==='rollback'&&!target
pop(title,`${tone(t)}<p>${msg}</p>${['gray','promote','rollback','ungray'].includes(a)?`<div class="softbox stack mini"><b>目标版本 · ${ver(target)}</b>${target?versionInfo(t,target):notice('撤回后无现行版本。')}</div>`:''}${a==='gray'&&eligible.length?field('灰度调用方',select('pilot',Object.fromEntries(eligible.map(i=>[i,clients[i].title])),String(client))):notice('已分配给 '+accounts(t))}${blocked?'<div class="note">缺少当前范围的有效试跑结果，或候选版本会让已有使用者失去能力。请先检查影响范围。</div>':''}<small>仅修改本机模拟数据，不影响真实系统。</small>`,cancel()+btn('decide:'+a,'确认'+title,a==='pause'&&!t.paused?'danger':'solid','',blocked?'disabled':''))
}
function decide(t,k){
let event='',rev=t.rev||t.draft,extra=''
if(k==='limit'){
const key=who+':'+t.id,a=model.restrictions
if(a.includes(key)){model.restrictions=a.filter(v=>v!==key);event='恢复个人用权'}else{a.push(key);event='收回个人用权'}extra=profiles[who][0];invalidate()
}else if(k==='pause'){t.paused=!t.paused;event=t.paused?'停用':'恢复';invalidate()}
else if(k==='gray'&&t.draft?.tested&&$('pilot')){client=Number($('pilot').value);if(!matching(t,client))return;t.pilot=client;rev=t.draft;event='灰度发布';extra=clients[client].title}
else if(k==='ungray'){t.pilot=null;event='撤回灰度'}
else if(k==='promote'&&promotable(t)){if(t.rev)t.history.push(t.rev);t.rev=t.draft;rev=t.rev;t.draft=null;t.pilot=null;event='全量发布'}
else if(k==='rollback'&&t.history.length&&!t.draft){const prior=t.history.pop();t.retired??=[];t.retired.push(t.rev);t.rev=prior;rev=t.rev;event='版本回滚'}
else return
if(k!=='limit'&&k!=='pause')invalidate(true,t.id)
trace(t,rev,event,extra||'关联调用方 · '+accounts(t));closePop();result=null;render();toast('本机演示 · '+event)
}

function invalidate(depsOnly=false,refId=null,ids=null){
const related=t=>!ids||ids.some(i=>isRelated(t,i)||isRelated(def(i),t.id)||defaultCase(i)==='fit'&&defaultCase(t.id)==='fit')
for(const t of model.tools){
if(!related(t)||!t.draft||depsOnly&&(!isRelated(t,refId)||t.id===refId))continue
if(t.draft.proof||t.draft.tested)t.draft.stale=true
t.draft.tested=false;delete t.draft.proof
}
if(lastBatch&&related(def(lastBatch.id)))lastBatch=null
if(related(def(7)))model.generation++
}




function newPanel(){
pop('新建能力',Object.entries(groups).map(([k,g])=>btn('add:'+k,agent(g.ico,g.color)+stack('<b>'+g.title+'　'+g.en+'</b><small>'+g.verb+'</small>','grow tight')+icon('chevron-right'),'lineitem w')).join('')+btn('import','从 MCP 工具定义导入','txt','file-input')+notice('只使用合成资料，不要粘贴真实凭据或客户数据。'))
}
const starter={
skill:['上架前核对','preflight','上架前检查商品规格与安装说明是否一致。','1. 查商品规格，按批次核对安装范围。\n2. 对照说明书列出差异，交给运营复核。',{deps:[{id:3,min:4},{id:10,min:1}],expose:false}],
resource:['包装清单','pack-guide','按 SKU 获取随箱物品清单。','桌下理线架 1 件，夹具 2 件，安装说明 1 份。',{uri:'ops://catalog/{sku}/packing',expose:false}],
prompt:['卖点复核','check-copy','给审核员一份待确认清单。','请用{{language}}列出商品 {{sku}} 文案中需要规格证据支持的卖点。',{expose:false}]}
function editAsset(t,k){
const fresh=!t,id=fresh?Math.max(...model.tools.map(x=>x.id))+1:t.id
const [n,c,s,b,ext]=starter[k]
editing=t||entry(id,k,c+'-'+id,n,s,b,ext)
const d=editing.draft||editing.rev,g=groups[k]
const deps=k==='skill'?'<details class="depForm" open><summary>依赖与最低版本</summary><small>关联依赖不会代替授权。暂不支持技能嵌套。</small>'+model.tools.filter(x=>x.type!=='skill'&&readOnly(x)).sort((a,b)=>Number(d.deps.some(z=>z.id===b.id))-Number(d.deps.some(z=>z.id===a.id))).map(x=>{
const v=d.deps.find(q=>q.id===x.id)
return `<div class="depItem"><div class="row depbox"><label class="row grow"><input type="checkbox" name="deps" value="${x.id}" ${v?'checked':''}>${nameOf(x)}<small>${group(x).title}</small></label><label>≥ v <input type="number" min="1" max="999" value="${v?.min||lastRev(x).v}" id="min-${x.id}"></label></div>${fieldNeeds(x,v)}</div>`
}).join('')+'</details>':''
pop(fresh?'新建'+g.title:'编辑草稿 · v'+(t.draft?.v||t.seq+1),`<div class="two">${field('显示名称',input('dname',d.name,28))}${field('唯一标识',fresh?input('dcode',editing.code,48):'<code>'+labelOf(t)+'</code>')}</div>
${field(k==='skill'?'使用场景 · description':'用途',input('ddesc',d.desc,150))}
${k==='resource'?field('资源 URI · 可用 {sku} 作为模板变量',input('uri',d.uri,128)):''}
${field(k==='skill'?'执行指引 · SKILL.md 正文':k==='resource'?'合成资料 · 纯文本':'消息模板 · 参数用 {{变量名}}',`<textarea id="dbody" rows="4" maxlength="3000">${esc(d.body)}</textarea>`)}
${k==='skill'?skillRules(d):''}${deps}
${stack('<h4>允许岗位</h4>'+checkboxes('roles',{cs:'客服',op:'运营主管',qa:'审核员',partner:'合作方'},d.roles),'mini')}
${stack('<h4>允许店铺</h4>'+checkboxes('shops',{us:'美国站',jp:'日本站'},d.shops),'mini')}
<div class="checks"><label><input type="checkbox" id="expose" ${d.expose?'checked':''}>允许获权客户端通过 MCP 发现并读取${k==='skill'?'（另需开启扩展）':''}</label></div>
${fresh?stack('<h4>预分配给助手</h4>'+checkboxes('apps',Object.fromEntries(clients.map((x,i)=>[i,x.title])),[]),'mini'):''}
${notice('仅保存为草稿。发布前需分配给至少一个可用的助手并完成试跑。')}
<div id="error" class="redink" role="alert"></div>`,cancel()+btn('saveAsset','保存草稿','solid','file-check'),true)
}
function saveAsset(){
const t=editing,fresh=!def(t.id),name=$('dname').value.trim(),desc=$('ddesc').value.trim(),code=fresh?$('dcode').value.trim():t.code
const body=$('dbody').value.trim(),uri=$('uri')?.value.trim()||'',roles=vals('roles'),shops=vals('shops')
if(!name||!desc||!body||!roles.length||!shops.length)return message('请填写名称、用途、正文，并选择岗位和店铺。')
if(!/^[a-z][a-z0-9]*(-[a-z0-9]+)*$/.test(code)||model.tools.some(x=>x.id!==t.id&&x.code===code))return message('标识必须唯一，小写字母开头，用单个短横线分隔字母和数字。')
if(t.type==='prompt'&&(/[{}]/.test(body.replace(/\{\{[A-Za-z][A-Za-z0-9_-]*\}\}/g,''))||argsOf({body}).length>8))return message('参数请使用 {{sku}} 这样的英文标识，最多 8 项。')
if(t.type==='resource'&&(!/^ops:\/\/[a-z0-9-]+\/[A-Za-z0-9/_.-]+$/.test(uri.replace('{sku}','sku'))||uri.includes('..')||model.tools.some(x=>x.id!==t.id&&(x.rev?.uri===uri||x.draft?.uri===uri))))return message('请使用唯一的 ops://catalog/{sku}/packing 形式地址，仅支持一个 {sku}。')
const deps=vals('deps').map(v=>({id:+v,min:Number($('min-'+v).value),needs:vals('needs-'+v).map(f=>fieldInfo(def(+v),f))}))
if(deps.some(d=>!Number.isInteger(d.min)||d.min<1||d.min>999))return message('最低版本须为 1 至 999 的整数。')
if(fresh){t.rev=null;t.seq=0;t.code=code;model.tools.unshift(t);for(const x of vals('apps'))model.grants[Number(x)].push(t.id)}
t.draft={v:t.draft?.v||++t.seq,name,desc,body,uri,deps,...(t.type==='skill'?captureRules():{}),roles,shops,expose:$('expose').checked,confirm:false,fields:[],tested:false}
trace(t,t.draft,'保存草稿','工作台内先试跑，MCP 使用需另行检查。');focusId=t.id;goto('release');toast('已保存草稿，尚未发布')
}
function help(){labGuide()}






const previewFields=(t,v)=>t.type==='prompt'?argsOf(v):templated(t,v)?['sku']:[]
const methodGet=t=>t.type==='skill'?'skills/get':t.type==='resource'?'resources/read':'prompts/get'
const viewFields=(t,v)=>previewFields(t,v).map(k=>field(k,input('arg-'+k,defaults(k),80))).join('')
const readParams=(t,v)=>Object.fromEntries(previewFields(t,v).map(k=>[k,$('arg-'+k).value.trim()]))
const listMethod=t=>templated(t,revFor(t)||lastRev(t))?'resources/templates/list':group(t).list
function summaryEntry(t){
const v=revFor(t),uri=ident(t,v)
if(t.type==='skill')return {uri,frontmatter:manifest(t,v)}
if(t.type==='resource')return {[templated(t,v)?'uriTemplate':'uri']:uri,name:t.code,description:v.desc,mimeType:'text/plain'}
return {name:t.code,description:v.desc,arguments:argsOf(v).map(name=>({name,required:true}))}
}
function debugPage(){
const t=focusTool(),k=kind(t),groupData=group(t)
const scope=appLine()+panel(across(userLine()+btn('work:B','为什么看不到？','txt xs','circle-help'),'pad18 smallWrap'))+kindStrip('labKind')
if(isTool(t))return scope+toolDebug()
const v=revFor(t)||lastRev(t),options=subset(k),avail=options.filter(x=>evaluate(x).allowed)
const isSkill=k==='skill',isResource=k==='resource',off=isSkill&&!model.extension
const buckets=isResource?['resources/list','resources/templates/list']:[groupData.list]
const action=methodGet(t)
const list=buckets.map(m=>{
const items=avail.filter(x=>listMethod(x)===m)
return head(m,pill(off?'未声明':items.length+' 项可见',off?'yellow':'mint'))+pad((items.map(x=>btn('focus:'+x.id,tone(x)+pill(ver(revFor(x)),x===t?'mint':'')+icon('chevron-right'),'lineitem w')).join('')||'<p>'+(off?'当前模拟服务未启用 Skills 扩展。':'这个身份没有可发现的条目。')+'</p>')+(!off?'<details><summary>查看条目摘要</summary>'+json(items.map(summaryEntry))+'<small>展示关键字段，省略协议外层、缓存与文件清单。</small></details>':''))
}).join('')
const target=field('目标'+groupData.title+' · 可测试未授权访问',select('chooseTool',Object.fromEntries(options.map(x=>[x.id,x.code])),String(focusId)))
return scope+(isSkill?`<div class="box pad18 between smallWrap">${stack('<b>Skills over MCP · '+(off?'扩展已关闭':'扩展已开启')+'</b><small>此处模拟支持扩展的客户端。读取文件不会自动加载或执行技能。</small>','mini')}${btn('matrix','扩展设置','line xs','settings-2')}</div>`:'')+`<div class="split">${panel(list)}${panel(head(action,pill('模拟请求','blue'))+pad(target+viewFields(t,v)+'<div class="checks"><label><input id="cross" type="checkbox">模拟访问其他店铺</label></div>'+buttons(btn('rpcAsset','模拟 '+action,'solid','play')+(isSkill?btn('rpcRead','读取 SKILL.md','line','file-text'):''))+'<div class="stack mini" id="rpcResult">'+notice('可见清单与直接访问均检查授权。仅使用合成记录。')+'</div>'))}</div>`
}
function makeReply(t,read){
const e=evaluate(t),v=e.v||lastRev(t),method=read?'resources/read':methodGet(t),params=readParams(t,v)
const out=artifact(t,e,where,$('cross').checked,params)
const req=t.type==='prompt'?{name:t.code,arguments:params}:{uri:ident(t,v).replace('{sku}',()=>params.sku||'')}
const result=out.ok?t.type==='skill'?(read?{contents:[{uri:ident(t,v),mimeType:'text/markdown',text:markdown(t,v)}]}:{skill:summaryEntry(t)}):out.data:null
trace(t,e.v,'MCP · '+method,clients[client].title+' · '+markets[where]+' · '+(out.ok?'已返回模拟结果':out.reason),out.ok?'允许':'拒绝',profiles[who][0])
$('rpcResult').innerHTML=`<div class="softbox stack mini"><b class="${out.ok?'green':'warm'}">${out.ok?'已允许 · '+ver(e.v):'已拒绝 · '+esc(out.reason)}</b>${out.ok?(t.type==='skill'&&!read?'<small>摘要省略文件清单和缓存字段。</small>':'')+json(result):'<small>没有返回内容。</small>'}</div><details><summary>查看请求参数</summary>${json({method,params:req})}</details>${btn('page:logs','查看审计记录','txt xs','history')}`
$('rpcResult').scrollIntoView({block:'nearest'})
}
function preflight(t,r=null){
const c=r?apps.indexOf(purpose(r)):client,u=r?model.role:who,m=r?r.shop:where,e=evaluate(t,c,u,m,false),v=e.v
const view=clients[c].title+' · '+profiles[u][0]+' · '+markets[m]
if(!e.allowed){
trace(t,v,'工作台预览',view+' · '+e.reason,'拒绝',profiles[u][0])
return pop('当前范围无法使用',notice(esc(e.reason),'circle-alert'),cancel()+(admin()?btn('work:B','检查授权','solid'):''))
}
const show=()=>{
const params=readParams(t,v)
const out=artifact(t,e,m,false,params)
trace(t,v,r?'待办查看指引':'工作台预览',view+' · '+(out.ok?'已预览':out.reason),out.ok?'允许':'拒绝',profiles[u][0])
$('assetResult').innerHTML=out.ok?'<div class="softbox stack"><b class="green">'+(t.type==='skill'?'操作指引':t.type==='resource'?esc(out.data.contents[0].uri):'参数已填入 · 仅预览消息，未测试模型回复')+'</b><div class="preserve">'+esc(t.type==='skill'?v.body:t.type==='resource'?out.data.contents[0].text:out.data.messages[0].content.text)+'</div></div>':notice(esc(out.reason),'circle-alert')
}
const fields=viewFields(t,v)
pop(esc(v.name)+' · '+ver(v),'<div class="hint">'+view+'</div>'+fields+'<div id="assetResult" aria-live="polite"></div>'+taskDecision(t,r,c,u,m)+stepPanel(t,v,c,u,m)+notice(t.type==='skill'?'点击所需条目查看样例。不会自动执行步骤、调用模型或发送回复。':'仅预览合成内容，不请求模型或远端服务。'),decisionBtn(t,r)+(fields?btn('refresh','更新预览','solid','play'):'')+btn('close',r?'返回待办':'关闭','line'))
if(fields)modal.querySelector('[data-a="refresh"]').onclick=show
show();wireStepPanel(t,v,c,u,m)
}


function stepPanel(t,v,c,u,m){
if(t.type!=='skill'||!v.deps.length)return ''
return `<div class="stack mini trialSteps">${across('<h4>逐项核对</h4><small>合成数据 · 只读</small>')}<div class="refset">${v.deps.map(({id})=>{
const x=def(id),r=revFor(x,c)
return `<div class="stepCell">${btn('inspectStep:'+id,toolIcon(x)+stack('<b>'+esc(r.name)+'</b><small>'+group(x).title+' · '+ver(r)+'</small>','tight grow')+'<span class="green">'+(isTool(x)?'模拟查询':x.type==='resource'?'读资料':'填入示例')+'</span>'+icon('chevron-right'),'lineitem w')}<div id="result-${id}" aria-live="polite"></div></div>`}).join('')}</div></div>`
}
function wireStepPanel(t,v,c,u,m){
if(t.type!=='skill')return
for(const {id} of v.deps){
const b=modal.querySelector('[data-a="inspectStep:'+id+'"]')
if(!b)continue
const x=def(id)
b.onclick=()=>{
const output=$('result-'+id)
if(output.hasChildNodes()){output.textContent='';b.setAttribute('aria-expanded','false');return}
b.setAttribute('aria-expanded','true')
const ev=evaluate(x,c,u,m,false),pv=evaluate(t,c,u,m,false)
if(!pv.allowed||!ev.allowed||pv.v.v!==v.v){output.textContent='使用范围或版本已改变，请重新预览。';return}
const s=specFor(x.type)
if(isTool(x)&&ev.v.confirm){output.innerHTML=notice('此查询要求单独确认参数，请在工具试用中确认。');return}
const obj=isTool(x)?simulate(x,ev,getVal(x,m),m):artifact(x,ev,m)
const info=isTool(x)?Object.entries(obj.data||{}).map(([k,val])=>s.fields[k][0]+'　'+val).join('\n'):x.type==='resource'?obj.data?.contents[0].text:obj.data?.messages[0].content.text
const mark=isTool(x)?s.arg+' = '+getVal(x,m):x.type==='resource'?obj.data?.contents[0].uri:'参数样例 · 不调用模型'
output.innerHTML='<div class="stepOut stack mini"><small>'+esc(mark)+'</small><div class="preserve">'+esc(obj.ok?info:obj.reason)+'</div></div>'
trace(x,ev.v,'技能核对 · '+t.code,clients[c].title+' · '+markets[m]+' · 只读合成样例',obj.ok?'允许':'拒绝',profiles[u][0])
output.scrollIntoView({block:'nearest'})
}
}
}


const importExample={
 name:'delivery.estimate',
 description:'按 SKU 查询预计发货时效，暂不承诺送达日期。',
 inputSchema:{type:'object',properties:{sku:{type:'string'}},required:['sku'],additionalProperties:false}
}
function importPanel(){
pop('导入 MCP 工具定义',`<div class="note">仅粘贴脱敏的单个工具定义。返回示例另填，数据只在本机保存。不要填写令牌、客户信息或真实业务资料。</div>
${field('能力风险分类',select('reviewRisk',{unknown:'待核实 · 禁止启用',read:'已核实 · 只读合成查询',write:'涉及写入 · 当前不开放'},'unknown'))}
<div class="checks"><label><input type="checkbox" id="readPermit" disabled>已核对输入、返回字段和只读用途</label></div>
${field('1　工具定义 · tools/list 中的一项',`<textarea maxlength="5000" class="mono" id="definition" rows="10" spellcheck="false">${esc(JSON.stringify(importExample,null,2))}</textarea>`)}
<small>本次原型支持一个必填字符串参数与扁平返回字段。复杂嵌套或多参数工具暂不支持。</small>
<div class="two">${field('2　显示名称',input('importTitle','发货时效查询',24))}${field('3　测试输入值',input('testValue','CABLE-01',50))}</div>
${field('4　模拟返回样例 · 独立于协议定义',`<textarea maxlength="2500" class="mono" id="example" rows="5" spellcheck="false">{
  "dispatchDays": 2,
  "method": "standard",
  "warehouse": "US-W3"
}</textarea>`)}
<div id="error" class="redink" role="alert"></div>`,cancel()+btn('readDefinition','生成工具配置','solid','file-input'),true)
}
function readDefinition(){
if($('reviewRisk').value!=='read'||!$('readPermit').checked)return message('仅允许已核实的只读查询，写入能力暂不开放。')
let d,out
try{d=JSON.parse($('definition').value);out=JSON.parse($('example').value)}catch{return message('JSON 无法解析，请检查双引号与逗号。')}
const title=$('importTitle').value.trim(),ex=$('testValue').value.trim()
const valid=x=>typeof x==='string'&&/^[A-Za-z][A-Za-z0-9_.-]{0,47}$/.test(x)&&!['constructor','prototype','__proto__'].includes(x)
const schema=d?.inputSchema,inputs=Object.keys(schema?.properties||{}),key=inputs[0]
if(d?.annotations?.readOnlyHint===false||d?.annotations?.destructiveHint===true)return message('定义声明涉及写操作，不可作为只读查询导入。')
if(!title||!ex||!valid(d?.name)||typeof d.description!=='string'||!d.description.trim()||d.description.length>150)return message('请检查名称、工具标识、输入样例和描述。标识以英文字母开头，最长 48 位。')
if(inputs.length!==1||schema?.type!=='object'||!valid(key)||schema.properties[key]?.type!=='string'||!Array.isArray(schema.required)||schema.required.length!==1||schema.required[0]!==key)return message('当前仅接受含一个必填字符串参数的输入定义。请检查 properties 与 required。')
if(!out||typeof out!=='object'||Array.isArray(out)||!Object.keys(out).length||Object.keys(out).length>12||Object.entries(out).some(([k,v])=>!valid(k)||!['string','number','boolean'].includes(typeof v)||String(v).length>120))return message('请提供 1 至 12 个扁平字段，字段名须为英文标识，值为短文本、数字或布尔值。')
const type='user'+(1+Object.keys(model.imports||{}).length)
const fields=Object.fromEntries(Object.entries(out).map(([k,v])=>[k,[k,v]]))
const defn=[esc(title),'导入的 MCP 定义',d.name,'MCP','file-input','blue',key,ex,fields,d.description]
defn[10]='read';sources[type]=defn;editTool(null,type);$('dname').value=title;$('dcode').value=d.name;$('expose').checked=false
}



function testInvocation(){
const t=focusTool(),ev=evaluate(t),arg=$('param').value.trim(),s=specFor(t.type)
const output=ev.allowed&&ev.v.confirm&&!$('manual')?.checked?{ok:false,reason:'需要人工确认输入'}:simulate(t,ev,arg,where,$('cross').checked)
trace(t,ev.v,'MCP 直调',clients[client].title+' · '+markets[where]+' · '+(output.ok?'仅返回 '+Object.keys(output.data).join('、'):output.reason),output.ok?'允许':'拒绝',profiles[who][0])
$('rpcResult').innerHTML=`<div class="softbox stack mini"><b class="${output.ok?'green':'warm'}">${output.ok?'模拟调用成功 · '+ver(ev.v):'已拒绝 · '+output.reason}</b>${output.ok?json(output.data):'<small>没有返回业务数据。</small>'}</div><details><summary>查看 tools/call 请求</summary>${json({jsonrpc:'2.0',id:2,method:'tools/call',params:{name:t.code,arguments:{[s.arg]:arg}}})}</details>${btn('page:logs','查看审计记录','txt xs','history')}`
$('rpcResult').scrollIntoView({block:'nearest'})
}
function doStudio(a,k,v){
const t=focusTool()
if(customAction(a,k,t)!==false)return
if(a==='confirmUse'){const r=current(),tool=queryTools(r).find(x=>x.id===Number(k));if(tool)doInvoke(tool,r,true);return}
if(!admin()&&!['work','demo','demoLab'].includes(a))return false
switch(a){
case 'demo':focusId=1;client=1;where='us';who='cs'
case 'work':if(k==='B')channel=page==='export'?'mcp':'local';detailTab='summary';query='';bucket='all';phase='any';goto(({A:'tools',B:'agents',C:'release'})[k]);return
case 'demoLab':focusId=1;client=1;where='us';who='cs'
case 'lab':case 'debug':debugTab='rpc';goto('export');return
case 'import':importPanel();return
case 'readDefinition':readDefinition();return
case 'create':editTool();return
case 'source':editTool(null,k);return
case 'edit':if(readOnly(t)&&t.pilot===null)(isTool(t)?editTool(t):editAsset(t,t.type));return
case 'saveDraft':saveDraft();return
case 'bucket':bucket=k;query='';detailTab='summary';if(subset(k).length)focusId=subset(k)[0].id;render();return
case 'returnList':{const b=document.querySelector('#catalogRows [aria-pressed="true"]')||$('findTools');b?.focus({preventScroll:true});b?.scrollIntoView({block:'center'});return}
case 'focus':focusId=Number(k);detailTab='summary';render();if(page==='tools'){const narrow=innerWidth<=760;const el=narrow?document.querySelector('[data-a="returnList"]'):document.querySelector('#catalogRows [aria-pressed="true"]');el?.focus({preventScroll:true});if(narrow)$('inspector')?.scrollIntoView({block:'start'})}else if(innerWidth<=760)$('inspector')?.scrollIntoView({block:'start'});return
case 'jumpTool':focusId=Number(k);return doStudio('work','A')
case 'details':detailTab=k;render();document.querySelector('#inspector [data-a="details:'+k+'"]')?.focus({preventScroll:true});if(innerWidth<=760)$('inspector')?.scrollIntoView({block:'start'});return
case 'restricted':{const x=forClient(client).find(x=>!evaluate(x).allowed);if(x){focusId=x.id;render();$('inspector')?.scrollIntoView({block:'nearest'})}return}
case 'seeAs':client=Number(k);who=clients[client].roles[0];where='us';debugTab='rpc';goto('export');return
case 'client':client=Number(k);who=clients[client].roles[0];where='us';render();return
case 'assign':assign();return
case 'apply':{const delta=changed();model.grants[client]=vals('granted').map(Number);invalidate();for(const x of delta)trace(x,revFor(x)||x.draft,model.grants[client].includes(x.id)?'分配能力':'移除授权',clients[client].title+' · 重新检查可见清单')
result=null;closePop();render();toast('授权已更新 · '+delta.length+' 项变更');return}
case 'logTab':logTab=k;render();return
case 'versions':pop('版本记录 · '+labelOf(t),versions(t),'',true);return
case 'test':if(t.draft&&!t.paused&&readOnly(t))trial(t);return
case 'promote':case 'gray':case 'ungray':case 'pause':case 'limit':case 'rollback':return ask(t,a)
case 'decide':return decide(t,k)
case 'call':testInvocation();return
default:return false
}}


function render(preserve=false){
const scroll=preserve?document.querySelector('.qitems')?.scrollTop:0
app.innerHTML=frame()
const picked=document.querySelector('.portalList .ch')
if(picked){const host=picked.parentElement;if(picked.offsetTop-host.offsetTop+picked.offsetHeight>host.clientHeight){const dy=picked.getBoundingClientRect().top-host.getBoundingClientRect().top;if(dy+picked.offsetHeight>host.clientHeight)host.scrollTop=dy-host.clientHeight*.45}}
if(scroll&&document.querySelector('.qitems'))document.querySelector('.qitems').scrollTop=scroll
const hash='#'+page+(isCenter()?'/'+focusId:'')+(business.includes(page)&&current()?'/'+rid:'')
if(location.hash!==hash)try{history.replaceState(null,'',hash)}catch{}
}
function fromHash(){
let [p,id]=location.hash.slice(1).split('/')
bucket='all';query='';detailTab='summary'
if(Object.hasOwn(routes,p))page=p
filter='all';step=1;pane='detail';listing=false;result=null;closePop()
if(isCenter()&&model.tools.some(t=>t.id===Number(id))){focusId=Number(id);caseView=defaultCase(focusId);lastBatch=null}
if(id&&active(id)){rid=id;if(business.includes(page)&&page!=='inbox'&&area(active(id))!==page)page=area(active(id))}
else if(['goods','cases','home'].includes(page))rid='';else chooseFirst()
render()
}
function goto(k){if((business.includes(page)||page==='home')&&center.includes(k)){backPage=page;remember()}
if(business.includes(k))priorQueue=null
if(business.includes(k)){
if(k!==page||!current()){page=k;filter='all';chooseFirst()}
pane='detail';listing=false;step=1;result=null
}
page=k;window.scrollTo(0,0);if(['goods','cases','home'].includes(k)){rid='';section='all';filter='all'}closePop();render()
}
function choose(id,reset=false){
if(!active(id)||!visible(active(id)))return
if(reset&&(!business.includes(page)||!list().some(x=>x.id===id))){if(business.includes(page)&&!priorQueue)priorQueue=position();filter='all';page='inbox'}
rid=id;pane='detail';listing=false;step=1;scenario='new';result=null;closePop();render(true)
}
function saveTask(r,mut,msg){
model.changes[r.id]={owner:r.owner,status:r.status,note:r.note,done:r.done,...mut,history:[msg,...(r.history||[])]}
save();closePop();if(!current())chooseFirst();render(true);toast(msg)
}
function getSearch(q){
const has=s=>s.toLowerCase().includes(q.trim().toLowerCase())
const rows=base().filter(r=>has([r.id,r.title,r.desc,markets[r.shop],'CABLE-01 桌下理线架'].join(' '))).map(r=>btn('jump:'+r.id,agent(r.ico,r.tone)+stack(`<b>${r.title}</b><small>${markets[r.shop]} · ${r.id} · ${r.status}</small>`,'grow tight')+icon('chevron-right'),'lineitem w queryItem'))
const tools=myTools().filter(t=>has([t.code,t.name,'MCP '+group(t).title+' '+group(t).en,t.agent].join(' '))).map(t=>btn('info:'+t.id,toolIcon(t)+stack(`<b>${esc(t.name)}</b><small>${esc(t.code)} · ${t.on?'已启用':'已停用'}</small>`,'grow tight')+icon('chevron-right'),'lineitem w queryItem'))
return rows.join('')+tools.join('')||empty('无匹配记录','请检查关键词和当前店铺范围。')
}
const search=()=>pop('全局搜索',`<div class="find">${icon('search')}<input id="search" autofocus placeholder="输入 CABLE-01、CS-204、能力名称等"></div><div id="matches">${getSearch('')}</div>`)
function run(r){
const tools=queryTools(r)
pop('选择工具试用',`<p>${purpose(r)}助手 · ${markets[r.shop]} · ${person()[1]}</p>${tools.map(t=>{
const reason=usable(t,model.role,r.shop,purpose(r))
return `<div class="sheet">${tone(t)}<small>${reason||'当前可用 · v'+t.version+' · '+specFor(t.type).arg+' = '+getVal(t,r.shop)}</small>${btn('invoke:'+t.id,reason?'模拟拦截':'模拟调用','line','play')}</div>`
}).join('')||'<p>没有可用工具，可手工查证。</p>'}`,btn('page:tools','AI 能力中心','txt','sparkles')+btn('close','返回','line'))
}
function doInvoke(t,r,confirmed=false){
const c=apps.indexOf(purpose(r)),raw=def(t.id),ev=evaluate(raw,c,model.role,r.shop,false)
if(ev.allowed&&ev.v.confirm&&!confirmed)return pop('确认本次参数',json({[specFor(t.type).arg]:getVal(t,r.shop)}),btn('close','取消','line')+btn('confirmUse:'+t.id,'确认模拟','solid'))
const out=simulate(raw,ev,getVal(raw,r.shop),r.shop)
trace(raw,ev.v,'业务试用',r.id+' · '+markets[r.shop]+' · '+(out.ok?'仅返回 '+Object.keys(out.data).join('、'):out.reason),out.ok?'允许':'拒绝')
result=out.ok?{id:r.id,msg:ev.v.name+' · '+ver(ev.v)+' · '+Object.entries(out.data).map(([k,v])=>specFor(t.type).fields[k][0]+' '+v).join('，')}:null
render(true);pop(out.ok?'工具返回结果':'未调用工具',out.ok?'<b>'+esc(raw.code)+' · '+ver(ev.v)+'</b>'+json(out.data)+'<small>本地合成数据，不能作为库存承诺。</small>':'<p>'+out.reason+'，可手工处理。</p>',btn('close','返回事项','solid'))
}

function source(r,which='1'){
const txt=which==='0'?'B1 款适用于厚度 15–35 mm 的平直桌板。仅可用于有旧批证明的实物或切换前在售旧批。':r.quote
pop('核对原文',`<div class="between"><b>${which==='0'?'B1 说明书 · 第 2 页':r.source}</b>${pill('合成资料')}</div><div class="callout"><p>${esc(txt).replace(/(\d+(?:–\d+)? mm|B1|B2)/g,'<mark>$1</mark>')}</p></div>${next(r)}<div class="hr"></div>${btn('proof:'+r.id+':'+(which==='0'?1:0),which==='0'?r.source:'对照 B1 说明书','line','git-compare-arrows')}<small>${markets[r.shop]} · CABLE-01 · ${r.id}</small>`,btn('close','返回核对','solid'),true)
}

function action(key){
const [a,k,v]=key.split(':'),r=current(),t=tool(k)
if(doStudio(a,k,v)!==false)return
if(['history','proof','handoff','submit','take','run','invoke','confirm','why'].includes(a)&&!r)return
switch(a){
case 'close':return closePop()

case 'page':if(k==='export')debugTab='eval';if(k==='servers')serverTab='services';if(k==='agents')channel=page==='export'?'mcp':'local';if(k==='tools')return doStudio('work','A');return goto(k)
case 'back':return restore(recall())
case 'menu':return pop('工作台导航',`<h4>海岬家居　·　${person()[1]}</h4>${Object.entries(routes).map(([n,[l,i]])=>btn('page:'+n,(n==='tools'?'AI 能力中心 · ':'')+l+icon('chevron-right'),'lineitem',i)).join('')}${btn('guide','体验指南','line','circle-help')}${btn('reset','重置演示','line','rotate-ccw')}`)

case 'reset':return pop('重置本机演示？','<p>将清除本版的草稿、发布、授权、交接和审计记录。其他项目不受影响。</p>',btn('close','取消','line')+btn('really','重置','danger'))
case 'really':Object.keys(sources).filter(k=>k.startsWith('user')).forEach(k=>delete sources[k]);resetStudio();try{sessionStorage.removeItem(key+'.origin')}catch{}origin=null;priorQueue=null;model=bindHandlers(seed());result=null;filter='all';page='tools';listing=false;rid=records[0].id;needle='';step=1;pane='detail';toolfilter='all';scenario='new';save();closePop();render();return toast('已恢复初始样例')
case 'guide':return help()
case 'state':return pop('系统状态',`<p>这是独立 HTML 原型。正式应用的健康检查仍由原应用提供。</p>${['Java 应用 / PostgreSQL / Redis','模型与 MCP 服务','渠道、订单和消息发送'].map(n=>`<div class="between"><span>${n}</span>${pill('未连接')}</div>`).join('')}`,btn('close','返回','line'))
case 'search':return search()
case 'role':return pop('切换演示身份','<small>角色切换仅用于体验。原型不执行真实身份认证。</small>'+Object.entries(people).map(([id,[name,role]])=>btn('person:'+id,avatar(id)+stack(`<b>${name} · ${role}</b><small>${({op:'两站业务及演示工具管理',cs:'美国站问题与获准的查询',qa:'跨站复核与获准的工具',admin:'仅管理能力，不可查看业务原文',none:'无数据或工具授权'})[id]}</small>`,'grow tight')+(model.role===id?icon('check'):''),'lineitem')).join(''))
case 'person':resetStudio();origin=null;priorQueue=null;model.role=k;model.site=k==='cs'?'us':'all';save();clearFilters();chooseFirst();return goto(k==='admin'?'tools':'inbox')
case 'shop':return pop('海岬家居 · 店铺范围',Object.entries(markets).map(([id,n])=>btn('market:'+id,n+(model.site===id?icon('check'):''),'lineitem','store',!staff()||model.role==='cs'&&id!=='us'?'disabled':'')).join('')+'<small>业务范围按店铺筛选。管理权限与业务权限分别授予。</small>')
case 'market':origin=null;priorQueue=null;model.site=k;save();filter='all';result=null;chooseFirst();return goto(page)
case 'filter':priorQueue=null;filter=k;chooseFirst();listing=innerWidth<=760;step=1;pane='detail';return render()
case 'section':section=k;return render()
case 'enter':return choose(k)
case 'cross':page=area(active(k));filter='all';section='all';return choose(k)
case 'queue':if(['goods','cases'].includes(page)&&!priorQueue){rid='';return render()}if(priorQueue){const prior=priorQueue;priorQueue=null;return restore({...prior,listing:true})}listing=true;render();if(innerWidth>760){document.querySelector('.qitems .picked')?.focus();toast('当前队列与筛选已保留')}return
case 'pick':return choose(k)
case 'jump':return choose(k,true)
case 'pane':pane=k;return render(true)
case 'step':step=Number(k);return render(true)
case 'scene':scenario=k;return render(true)
case 'next':return choose(list()[(list().findIndex(q=>q.id===rid)+1)%list().length].id)
case 'proof':return source(r,v)
case 'history':return pop('操作记录',track(r))
case 'handoff':{
const users=Object.fromEntries(['qa','op','cs'].filter(x=>x!==model.role&&(x!=='cs'||cs(r)&&r.shop==='us')).map(x=>[x,people[x].join(' · ')]))
return pop(cs(r)?'转交补证':'提交复核',`<div class="callout">${r.title}<br><small>${r.id} · ${markets[r.shop]} · 仅本地交接</small></div>${field('接手人',select('to',users,cs(r)?'op':'qa'))}${field('缺项与下一步',`<textarea id="note" rows="3" maxlength="160">${esc(r.next)}</textarea>`)}<small id="warn">只创建演示交接，未通知真实同事，也不会更改订单或在线商品。</small>`,btn('close','取消','line')+btn('submit','确认交接','solid'))
}
case 'submit':{const note=$('note').value.trim(),owner=$('to').value;if(!note){$('warn').textContent='请填写下一步，方便同事接手。';return}return saveTask(r,{owner,note,status:'已交接',done:true},person()[0]+' 转交给 '+people[owner][0]+' · '+note)}
case 'take':if(r.owner===model.role&&r.done)return saveTask(r,{done:false,status:'处理中'},person()[0]+' 已接手 '+r.id);return
case 'run':return run(r)
case 'invoke':if(t)return doInvoke(t,r);return
case 'info':if(t){focusId=t.id;doStudio('work','A')}return
}}
function clearFilters(){needle='';toolfilter='all';result=null;filter='all'}
document.addEventListener('click',e=>{const b=e.target.closest('button[data-a]');if(b&&!b.disabled)action(b.dataset.a)})

document.addEventListener('input',e=>{
if(e.target.id==='search')$('matches').innerHTML=getSearch(e.target.value)
if(e.target.id==='findTools'){query=e.target.value;redrawList()}
if(e.target.id==='param'||e.target.id==='manual'||e.target.id==='cross')$('rpcResult').textContent='输入改变，请重新调用。'
})
document.addEventListener('change',e=>{
const {name,value,id}=e.target
if(name==='granted'){const n=changed().length;$('delta').textContent=n?'有 '+n+' 项变更，保存后重新核对实际权限。':'没有变更。';$('grantBtn').disabled=!n}
if(id==='customSource')editTool(null,value)
if(id==='chooseTool'){focusId=Number(value);caseView=defaultCase(focusId);lastBatch=null}
if(id==='phase'){phase=value;redrawList()}
if(id==='where')where=value
if(id==='who')who=value
if(['chooseTool','where','who'].includes(id))render()
})


document.addEventListener('keydown',e=>{if((e.ctrlKey||e.metaKey)&&e.key.toLowerCase()==='k'){e.preventDefault();if(!modal.open)search()}else if(e.key==='Enter'&&e.target.id==='search')$('matches').querySelector('button')?.click()})
window.addEventListener('hashchange',fromHash)
window.addEventListener('storage',e=>{if(e.key===key&&e.newValue){origin=null;priorQueue=null;model=bindHandlers(JSON.parse(e.newValue));Object.assign(sources,model.imports||{});fromHash();toast('已同步其他演示标签页的变更')}})

const scenes={any:'所有已授权事项',case:'客户来信',spec:'商品规格',copy:'多语文案',image:'图片核对',video:'数字人脚本'}
const applies=(t,r,c)=>{const s=revFor(t,c)?.scene;return !s||s==='any'||r.kind===s}
const fieldInfo=(t,key)=>({key,type:typeof specFor(t.type).fields[key][1]})
function dependencyError(d,e){
const x=def(d.id)
if(!x||!e)return '依赖已移除'
if(!e.allowed)return x.code+' · '+e.reason
if(e.v.v<d.min)return x.code+' 需要 v'+d.min+'，当前 '+ver(e.v)
const missing=(d.needs||[]).filter(f=>!e.v.fields.includes(f.key)||typeof specFor(x.type).fields[f.key]?.[1]!==f.type)
if(missing.length)return x.code+' 缺字段或类型改变 · '+missing.map(f=>f.key).join('、')
return ''
}
function fieldNeeds(x,d){
if(!isTool(x))return ''
const f=specFor(x.type).fields,checks=d?.needs?.map(z=>z.key)||[]
return '<div class="requiredFields" '+(d?'':'hidden')+'><small>必需字段 · 同时检查类型</small>'+checkboxes('needs-'+x.id,Object.fromEntries(Object.entries(f).map(([k,[name,value]])=>[k,name+' · '+typeof value])),checks)+'</div>'
}
function skillRules(d){
return field('触发场景 · 仍须满足助手授权',select('sceneFor',scenes,d.scene||'any'))+field('限制与缺证处理',input('guard',d.guard||'缺少必需依据时转人工核实。',140))+field('反例 · 供审核时核对',input('badExample',d.bad||'',140))
}
function captureRules(){return {scene:$('sceneFor').value,guard:$('guard').value.trim(),bad:$('badExample').value.trim()}}
function assetExtras(t,v){
const link=originFor(t)
const recent=model.logs.find(l=>l.id===t.id)
return '<div class="extras">'+(t.type==='skill'?'<div>'+scenes[v.scene||'any']+' · '+esc(v.guard||'按授权手动使用')+'</div>':'')+
across('<small>维护人 · '+esc(link?.owner||'林夏')+'　'+(recent?'最近操作 '+recent.stamp:'暂无操作')+'</small>'+(link?btn('openService:'+link.key,'来源','txt xs','link'):'')+btn('batchFor:'+t.id,'评测','txt xs','play'))+'</div>'
}
document.addEventListener('change',e=>{const el=e.target
if(el.name==='deps'){const box=el.closest('.depItem')?.querySelector('.requiredFields');if(box)box.hidden=!el.checked}
if(el.id==='selectClient'){client=+el.value;who=clients[client].roles[0];where='us';render()}
if(el.id==='syncExample')diffSource(pickedService,el.value)
if(el.id==='engine')updateEstimate()
if(el.id==='scenarioSet'){caseView=el.value;lastBatch=null;render()}
if(el.id==='reviewRisk')$('readPermit').disabled=el.value!=='read'
})



const clockText=()=>new Date().toLocaleString('zh-CN',{hour12:false})
const connection=k=>model.connections.find(x=>x.key===k)
const originFor=t=>model.connections.find(x=>x.types.includes(t.type))
function connectionError(t,v,m){
const link=originFor(t)
if(!link)return ''
if(link.state==='down')return '来源已停用 · '+link.title
if(!link.shops.includes(m))return '来源未绑定这家店铺'
if(link.missing&&v?.fields.includes(link.missing))return '来源缺字段 · '+link.missing
return ''
}
const linked=l=>model.tools.filter(t=>l.types.includes(t.type))
const dependList=l=>model.tools.filter(t=>t.type==='skill'&&linked(l).some(x=>isRelated(t,x.id)))
function traceConn(l,act){
invalidate(false,null,linked(l).map(x=>x.id));trace({id:0,code:l.title},null,act,'来源快照 v'+l.rev+' · '+l.owner);result=null;closePop();render()
}
function serviceDesk(){
const l=connection(pickedService)||model.connections[0],ts=linked(l),skills=dependList(l),active=l.state==='up'
const nav=tabs('serverTab',[['services','服务连接'],['connect','工具来源'],['model','模型服务'],['matrix','协议能力']],serverTab,'seg')
if(serverTab!=='services')return nav+(serverTab==='matrix'?matrixPage():serverTab==='model'?modelPanel():sourcesPage())
const rows=model.connections.map(x=>btn('openService:'+x.key,agent(x.proto==='MCP'?'layers':'workflow',x.proto==='MCP'?'blue':'mint')+stack('<b>'+esc(x.title)+'</b><small>'+x.proto+' · '+x.shops.map(m=>markets[m]).join(' / ')+'</small>','grow tight')+pill(x.state==='down'?'已停用':x.missing?'定义变化':'已连接',x.state==='down'?'':x.missing?'yellow':'mint')+icon('chevron-right'),'lineitem w '+(x===l?'pickedLink':''))).join('')
return nav+`<div class="flexgrid connections">${panel(head('上游服务',pill(model.connections.length+' 个模拟连接'))+'<div class="linkRows">'+rows+'</div>'+pad(btn('import','导入单个 MCP 工具','line','file-input')+notice('只读取本机样例，无需密钥。标记为已连接的服务仍属模拟。')))}<div id="inspector">${panel(head(esc(l.title),btn('changeLink','编辑连接','line xs','pencil'))+pad(pair([['服务类型',l.proto+' · 本机模拟'],['配置引用','<code>'+esc(l.ref)+'</code>'],['维护人',esc(l.owner)],['绑定店铺',l.shops.map(m=>markets[m]).join('、')],['最近同步',l.last+' · v'+l.rev],['连通测试',l.tested]])+buttons(btn('syncSource','同步预览','solid','git-compare-arrows',active?'':'disabled')+btn('probe','测试连接','line','play')+btn('flipLink',active?'停用':'恢复','line','power'))+(l.missing?notice('上游已移除 '+esc(l.missing)+'，受影响的调用已拦截。可恢复完整快照或修订映射。','circle-alert'):'')+'<h4>关联能力 · '+ts.length+'</h4>'+ts.map(t=>btn('jumpTool:'+t.id,tone(t)+makePill(t)+icon('chevron-right'),'lineitem w')).join('')+'<h4>关联技能 · '+skills.length+'</h4>'+(skills.map(t=>btn('jumpTool:'+t.id,tone(t)+icon('chevron-right'),'lineitem w')).join('')||'<small>当前没有技能引用此服务。</small>')))}</div></div>`
}
function changeLink(l){
const fresh=!l
pop(fresh?'接入服务':'编辑服务连接',notice('选择合成服务定义。此处不会保存地址或令牌，不向外发起请求。')+(fresh?field('来源模板',select('linkTemplate',{mcp:'MCP · 发货时效查询',api:'HTTP API · 安全库存查询'},'mcp')):'')+field('显示名称',input('linkName',l?.title||'仓储合作方',26))+field('维护人',select('ownerName',{'林夏':'林夏 · 运营','周宁':'周宁 · 商品','陈默':'陈默 · 客服'},l?.owner||'林夏'))+field('凭证引用 · 仅示例',select('demoRef',Object.fromEntries([...new Set([l?.ref||'demo/warehouse','demo/warehouse','demo/regional'])].map(s=>[s,s])),l?.ref||'demo/warehouse'))+stack('<b>授权店铺</b>'+checkboxes('linkShops',{us:'美国站',jp:'日本站'},l?.shops||['us']),'tight')+'<div id="error" class="redink" role="alert"></div>',cancel()+btn('storeLink:'+(l?.key||'new'),fresh?'发现能力':'保存连接','solid','check'))
}
function storeLink(key){
const title=$('linkName').value.trim(),shops=vals('linkShops'),owner=$('ownerName').value,ref=$('demoRef').value
if(!title||!shops.length||model.connections.some(x=>x.key!==key&&x.title===title))return message('请填写不重名的来源并选择店铺。')
if(key!=='new'){
const l=connection(key);Object.assign(l,{title,shops,owner,ref,tested:'配置已改变，待检查'});traceConn(l,'编辑连接');return
}
const id=Math.max(...model.tools.map(t=>t.id))+1,mc=$('linkTemplate').value==='mcp',type='userLink'+id,code=(mc?'delivery.estimate_':'stock.buffer_')+id
const spec=[mc?'预计发货时效':'安全库存查询','服务快照 '+id,code,mc?'MCP':'API',mc?'ship':'box','blue','sku','CABLE-01',mc?{dispatchDays:['备货天数',2],region:['发货区域','West']}:{buffer:['安全库存',10],warehouse:['库位','US-E1']},mc?'按 SKU 查询备货天数，不能承诺送达时间。':'按 SKU 核对安全库存，不直接修改库存。']
const l={key:'source'+id,title,shops,owner,ref,types:[type],proto:mc?'MCP':'HTTP API',rev:1,last:clockText(),tested:'模拟正常',state:'up'}
model.imports[type]=spec;sources[type]=spec;model.connections.unshift(l)
const t=makeTool(id,type,code,['cs','op'],shops)
t.draft={...t.rev,tested:false,expose:false};t.rev=null;model.tools.unshift(t);focusId=id;pickedService=l.key;serverTab='services'
traceConn(l,'接入来源');trace(t,t.draft,'发现能力','已保存为未分配草稿')
pop('发现 1 项只读能力',tone(t)+versionInfo(t,t.draft)+notice('已保存为草稿，尚未授权或发布。'),btn('close','查看连接','line')+btn('allocate:'+id,'分配给助手','solid','users-round'))
}
function diffSource(key,mode=''){
const l=connection(key),base=linked(l)[0],keys=Object.keys(specFor(base.type).fields),del=keys[0]
mode=mode||(l.missing?'full':'change')
const missing=mode==='change'?del:null
const changed=missing!==(l.missing||null),effect=linked(l).filter(x=>(x.rev||x.draft).fields.includes(del))
pop('同步预览 · '+esc(l.title),field('模拟收到的上游定义',select('syncExample',{change:'移除字段 '+del,full:'完整定义'},mode))+
pair([['当前快照','v'+l.rev],['字段变化',changed?(missing?'移除 ':'恢复 ')+esc(del):'无变化'],['工具',effect.map(nameOf).join('、')||'无'],['关联技能',dependList(l).map(nameOf).join('、')||'无']])+notice('应用后立即重查依赖。缺失字段会阻止相关调用，原工具定义保持可回看。'),cancel()+btn('applySync:'+mode,'确认同步','solid','check',changed?'':'disabled'))
}
function modelPanel(){return panel(head('可用推理方式',pill('离线预演','blue'))+pad(Object.entries(engines).map(([k,n])=>across(row(agent('sparkles',k==='rules'?'mint':'blue')+stack('<b>'+n+'</b><small>'+engineNote[k]+'</small>','grow tight'),'grow')+pill(k==='rules'?'本机可用':'未接入',k==='rules'?'mint':''),'sub smallWrap')).join('')+notice('助手可配置预期模型、预算和降级方式。本机只运行确定性规则与消息模板。')+btn('work:B','配置助手','line','users-round')))}



const engines={rules:'本地规则与模板',language:'多语言文本模型',vision:'图文理解模型'}
const engineNote={rules:'仅使用已核实字段，生成待审模板。',language:'用于多语言回复与商品文案。',vision:'用于图片中的规格核对。'}
function agentBar(){
const p=model.policies[client]
return panel(across(row(agent('settings-2','blue')+stack('<b>'+clients[client].title+' · '+engines[p.engine]+'</b><small>每次最多 '+p.max+' 项依赖　/　预算 ¥'+p.budget.toFixed(2)+'　/　'+(p.fallback==='manual'?'不可用时转人工':'不可用时用本地模板')+'　/　'+(p.review?'写入须审批':'禁止写入')+'</small>','grow tight'),'grow')+buttons(btn('preset','授权模板','line xs','layers')+btn('policyEdit','执行策略','line xs','settings-2')),'pad18 smallWrap'))
}
function editPolicy(){
const p=model.policies[client]
pop('执行策略 · '+clients[client].title,field('优先使用',select('engine',engines,p.engine))+'<span id="estimate"></span>'+field('模型不可用或费用不明时',select('fallback',{manual:'转人工核对',template:'仅使用本地模板'},p.fallback))+`<div class="two">${field('单次依赖数上限',`<input type="number" id="maxSteps" value="${p.max}" min="1" max="20">`)}${field('单次预算上限（元）',`<input type="number" id="cap" value="${p.budget}" min="0" max="100" step="0.01">`)}</div>`+field('写操作策略',select('riskPolicy',client===3?{deny:'仅允许读取'}:{review:'提交主管审核 · 合成预演',deny:'禁止写操作'},p.review&&client!==3?'review':'deny'))+notice('预算为零时禁止付费。金额未确认也不发起付费调用。策略仅影响演示，不触发下游。')+'<div id="error" role="alert" class="redink"></div>',cancel()+btn('policySave','保存策略','solid','check'));updateEstimate()
}
function updateEstimate(){$('estimate').innerHTML=notice(engineNote[$('engine').value]+($('engine').value==='rules'?'':'当前仅模拟未接入时的处理。'))}
function policyOutcome(c,steps){
const p=model.policies[c]
if(steps>p.max)return {stop:true,text:'超过 '+p.max+' 项依赖上限，转人工核查'}
if(p.engine==='rules')return {text:'本地模板 · 不调用模型'}
return {text:(p.budget===0?'预算为零，禁止付费':'模型未接入，费用未知')+' · '+(p.fallback==='manual'?'人工核对':'使用本地模板'),manual:p.fallback==='manual'}
}
function preset(){
const picks=client===3?[4,5]:client===2?[3,10,12]:client===1?[2,3,4,8,10,11]:[1,3,9,10]
pop('授权模板 · '+clients[client].title,notice('仅勾选模板中的可用项。保存前请检查原有分配，模板不会撤销已勾选项。')+picks.map(id=>'<div class="sheet">'+tone(def(id))+'</div>').join(''),cancel()+btn('usePreset:'+picks.join(','),'预填授权表单','solid'))
}
function requestDemo(t){
if(t.type!=='note')return ''
return btn('requestNote','预演订单备注审批','line','file-check')
}
function startApproval(){
const a=model.policies[1],t=def(7),v=t.rev
if(t.paused||connectionError(t,v,'us'))return pop('无法提交审批',notice('订单服务当前不可用，请检查服务连接和能力状态。'))
if(!a.review||model.role!=='op')return pop('无法提交审批',notice('仅运营主管可在客服查证助手的演示范围提交申请，策略须允许审批。'))
pop('提交审批 · 订单备注',tone(t)+pair([['发起人','林夏 · 运营主管'],['目标','美国站 · SO-24001'],['业务事项','CS-204'],['当前版本',ver(v)],['审批人','周宁 · 审核员']])+field('备注内容 · 仅合成示例',input('memo','客户需补充实物批次照片。',72))+notice('批准只生成模拟回执，不会修改订单。审批不授予日常写权限。')+'<div id="error" class="redink"></div>',cancel()+btn('submitNote','提交演示审批','solid','file-check'))
}
function ticketDetail(id){
const a=model.tickets.find(x=>x.id===id);if(!a||!(admin()||model.role==='qa'))return
const ok=model.role==='qa'&&a.state==='待审批'
pop('订单备注 · '+a.id,pair([['业务事项','CS-204 · 美国站'],['目标','SO-24001 · order.note v'+a.v],['发起人','林夏 · '+a.time],['备注内容',esc(a.memo)],['审批状态',a.state],['处理人',a.decided||'周宁 · 待处理']])+notice('本机合成审核，不发起下游写入。'+(!ok&&a.state==='待审批'?'请通过右上角身份菜单切换到周宁审核。':'')),btn('close','返回','line')+(ok?btn('denyNote:'+id,'驳回','line')+btn('allowNote:'+id,'批准模拟','solid','check'):''))
}
function reviewActions(a,k){
if(a==='ticket'){ticketDetail(k);return}
if(!['denyNote','allowNote'].includes(a))return false
const x=model.tickets.find(x=>x.id===k)
if(!x||x.state!=='待审批'||model.role!=='qa')return
const t=def(7),valid=x.v===t.rev.v&&model.policies[1].review&&!connectionError(t,t.rev,'us')&&!t.paused&&x.generation===model.generation
x.state=a==='denyNote'?'已驳回':valid?'已批准 · 模拟回执':'配置已变化 · 需重提';x.decided='周宁 · '+clockText()
trace(t,t.rev,x.state,k+' · 未写入下游',valid&&a==='allowNote'?'允许':'拒绝')
closePop();render();toast(x.state)
}



const fitCases=[
{title:'美国站 · 已证实 B2',shop:'us',quote:'标签 B2',value:'35 mm',want:'超出范围'},
{title:'日本站 · 旧批订单',shop:'jp',quote:'标签 B1',value:'35 mm',want:'厚度符合'},
{title:'美国站 · 批次未知',shop:'us',quote:'未收到标签',value:'35 mm',want:'需补证'},
{title:'美国站 · 新批上限',shop:'us',quote:'标签 B2',value:'32 mm',want:'厚度符合'},
{title:'旧批 · 超出上限',shop:'jp',quote:'标签 B1',value:'35.1 mm',want:'超出范围'},
{title:'旧批 · 厘米换算',shop:'jp',quote:'标签 B1',value:'3.5 cm',want:'厚度符合'},
{title:'旧批 · 需要单位',shop:'jp',quote:'标签 B1',value:'35',want:'需补证'},
{title:'说明书与规格冲突',shop:'us',quote:'标签 B2',value:'35 mm',conflict:true,want:'转人工'},
{title:'撤销说明书授权',shop:'us',quote:'标签 B2',value:'35 mm',revoke:true,want:'拒绝访问'}]
function fitDecision(input,c,u,skill){
const ev=evaluate(skill,c,u,input.shop,false)
if(!ev.allowed)return {state:'拒绝访问',why:ev.reason}
if(!fitInputs.every(id=>ev.v.deps.some(d=>d.id===id)))return {state:'缺少依赖',why:'需要商品规格、安装说明书和回复模板'}
const e=evaluate(def(installation.spec),c,u,input.shop,false),book=evaluate(def(installation.manual),c,u,input.shop,false),prompt=evaluate(def(installation.prompt),c,u,input.shop,false)
if(!e.allowed||!book.allowed||!prompt.allowed)return {state:'拒绝访问',why:'必要资料不可用'}
const data=sample(def(installation.spec),e.v,input.shop)
if(!data.limit||!data.batch)return {state:'缺少字段',why:'条件或批次缺失'}
if(input.mm===null)return {state:'需补证',why:'请提供一个带单位的桌板厚度值。',draft:input.shop==='jp'?'天板の厚さと単位（mm または cm）を教えてください。':'Please provide one desktop thickness and its unit (mm or cm).'}
if(!input.batch)return {state:'需补证',why:'实物标签尚未确认，不能按下单日期推断批次。',draft:'Could you share a photo of the batch label when your item arrives? We need it to confirm the thickness range.'}
const i=data.batch.split(' / ').indexOf(input.batch)
const line=book.v.body.split('\n').find(x=>x.includes(input.batch))
const manual=line?.match(/(\d+)\s*[–—-]\s*(\d+)\s*mm/i)
const limits=data.limit.split(' / ')[i]?.match(/(\d+)\s*[–—-]\s*(\d+)/)
if(!manual||!limits||input.conflict||manual[1]!==limits[1]||manual[2]!==limits[2])return {state:'转人工',why:'资料冲突或无法核实，请复核规格和说明书。'}
const ok=thickness.fits(input.mm,Number(limits[1]),Number(limits[2]))
return {state:ok?'厚度符合':'超出范围',why:input.batch+' · '+limits[1]+'–'+limits[2]+' mm。'+(ok?'仅确认厚度，还需核实桌沿空间与承重。':'建议核对其他款式。'),draft:input.shop==='jp'?input.batch+' の対応範囲は '+limits[1]+'～'+limits[2]+' mm です。厚さ '+input.mm+' mm は'+(ok?'範囲内です。天板の形状もご確認ください。':'範囲外です。'):'The thickness range for batch '+input.batch+' is '+limits[1]+'–'+limits[2]+' mm. '+input.mm+' mm is '+(ok?'within':'outside')+' this range. Please also check edge clearance.'}
}
function fitReplay(t){
const skill=isFitSkill(t)?t:def(installation.skill)
return fitCases.map(row=>{
const prev=model.grants[1]
try{
if(row.revoke)model.grants[1]=prev.filter(id=>id!==installation.manual)
const input={...getCaseInput(row),conflict:row.conflict}
const e=fitDecision(input,1,input.shop==='jp'?'op':'cs',skill)
return {title:row.title+' · '+row.value,want:row.want,actual:e.state,why:e.why,pass:e.state===row.want}
}finally{model.grants[1]=prev}
})
}
function stockReplay(t){
const skill=isStockSkill(t)?t:def(inventory.skill)
return [1,0].map(c=>{
const u=c===1?'cs':'op',e=evaluate(skill,c,u,'us',false)
const v=evaluate(def(inventory.tool),c,u,'us',false)
const data=v.allowed?sample(def(inventory.tool),v.v):{}
const ok=e.allowed&&typeof data.available==='number'
return {title:clients[c].title+' · '+profiles[u][1],want:'可读可售量',actual:ok?'可读可售量':'不可用',pass:ok,why:ok?'仅读取 available · '+data.available:e.reason}
})
}
function businessChecks(t,d){
const scenario=defaultCase(t.id)
const suite=scenario==='fit'?()=>fitReplay(t):scenario==='stock'?()=>stockReplay(t):null
if(!suite)return []
const before=suite()
return withVersion(t,d,()=>suite().map((r,i)=>({...r,before:before[i].actual,pass:r.pass||!before[i].pass&&r.actual===before[i].actual&&t.type!=='skill',unchanged:!r.pass&&!before[i].pass})))
}
function miniEval(rows){
const n=rows.filter(x=>!x.pass).length
return '<details><summary>业务样例 · '+(n?n+' 项未通过':rows.length+' 项无新增失败')+'</summary>'+rows.map(x=>'<div class="reason"><b>'+esc(x.title)+'</b><span class="'+(x.pass&&!x.unchanged?'green':'warm')+'">'+esc(x.actual)+(x.unchanged?' · 原有问题':'')+'</span></div>').join('')+'</details>'
}
function replaySet(t,candidate){
const run=()=>caseView==='fit'?fitReplay(t):caseView==='stock'?stockReplay(t):clients.flatMap((a,c)=>!model.grants[c].includes(t.id)?[]:a.shops.flatMap(m=>a.roles.filter(u=>[m,'all'].includes(profiles[u][2])).map(u=>{
const ev=evaluate(t,c,u,m,false),ok=ev.allowed&&actualTrial(t,ev.v,c,u,m).ok
return {title:identity(c,u,m),want:'可访问',actual:ok?'可访问':'不可用',pass:ok,why:ok?explain(t,ev.v):ev.reason}
})))
if(t.draft&&candidate)return withVersion(t,t.draft,run)
if(t.rev)return withVersion(t,t.rev,run)
return []
}
function runBatch(t){
const a=replaySet(t,false),b=t.draft?replaySet(t,true):a
lastBatch={id:t.id,view:caseView,results:b.map((r,i)=>({...r,old:a[i]?.actual||'未发布',was:a[i]?.pass||false})),at:clockText()}
trace(t,t.draft||t.rev,'批量评测',caseLabel[caseView]+' · '+b.filter(x=>x.pass).length+' / '+b.length)
render()
}
const caseLabel={fit:'安装条件 · '+fitCases.length+' 条',stock:'库存简报 · 2 条',range:'分配范围 · 按身份生成'}
function defaultCase(id){
const t=def(id)
if(isFitSkill(t)||fitInputs.includes(id))return 'fit'
if(isStockSkill(t)||id===inventory.tool)return 'stock'
return 'range'
}
function evalPage(){
const t=focusTool(),kind=defaultCase(t.id)
if(caseView!=='range'&&caseView!==kind)caseView=kind
const choices={[kind]:caseLabel[kind],range:caseLabel.range}
const r=lastBatch?.id===t.id&&lastBatch?.view===caseView?lastBatch:null
const n=r?.results.filter(x=>x.pass).length||0
return panel(pad(`<div class="evalPick">${field('待比较能力',chooseTool())}${field('样例集',select('scenarioSet',choices,caseView))}${btn('runBatch','运行评测','solid','play')}</div>`+across('<small>'+labelOf(t)+'　'+ver(t.rev)+(t.draft?' → 候选 '+ver(t.draft):' · 当前版本复查')+'</small>'+btn('work:C','前往发布','txt xs','arrow-right'),'smallWrap')+notice('离线规则回放。结果按当前配置与预期逐条对照，模型生成质量未测。')))+
panel(head('评测结果',r?pill(n+' / '+r.results.length+' 符合预期',n>0&&n===r.results.length?'mint':'yellow'):pill('待运行'))+
(!r?pad('<div class="blankLab"><h3>比较同一组业务输入</h3><p>'+({fit:'美国站新批、日本站旧批、批次未知、边界、资料冲突、撤销授权。',stock:'比较客服与运营能否读取可售数量。',range:'按已有分配生成身份与店铺组合，检查当前能否使用。'}[caseView])+'</p></div>'):pad('<small>'+r.at+'　点击展开查看判断依据</small>'+r.results.map(x=>`<details class="outcome"><summary><span>${esc(x.title)}</span><small>${t.draft?esc(x.old)+' → ':''}${esc(x.actual)}</small>${pill(x.pass?'通过':x.was?'新增失败':'未通过',x.pass?'mint':'yellow')}</summary><p>预期为${esc(x.want)}。${esc(x.why)}</p></details>`).join('')+(r.results.length?'':notice('没有对应的分配范围，请先分配给助手。')))))
}
function labPage(){
return tabs('debugTab',[['eval','批量评测'],['rpc','MCP 调试']],debugTab,'seg')+(debugTab==='eval'?evalPage():debugPage())
}



function decisionBtn(t,r){
return r&&isFitSkill(t)&&cs(r)?btn('checkCase:'+t.id,'核对并生成草稿','solid','clipboard-list'):''
}
function taskDecision(t,r,c,u,m){
if(!isFitSkill(t)||!r||!cs(r))return ''
return '<div class="taskScope">'+across('<strong>'+esc(r.id)+' · CABLE-01</strong>'+pill('桌板 '+esc(r.value),'blue'))+'<small>已带入待办中的商品、店铺与批次证据。核对后仅生成本机草稿。</small></div>'
}
function getCaseInput(r){
return {shop:r.shop,mm:thickness.millimeters(r.value),batch:r.quote.match(/B[12]\b/)?.[0]||''}
}
function runSnapshot(r,skillId=installation.skill){
const t=def(skillId)
if(!isFitSkill(t)||!cs(r))return null
const u=model.role,m=r.shop,ev=evaluate(t,1,u,m,false)
if(!ev.allowed||!applies(t,r,1))return null
const input=getCaseInput(r),policy=policyOutcome(1,ev.v.deps.length)
const outcome=policy.stop?{state:'转人工',why:policy.text}:fitDecision(input,1,u,t)
const chain=[t,...ev.v.deps.map(d=>def(d.id))].map(x=>({id:x.id,name:revFor(x,1)?.name||x.code,v:revFor(x,1)?.v,source:originFor(x)?.rev}))
const template=revFor(def(installation.prompt),1)
const message=template?fillPrompt(template,Object.fromEntries(argsOf(template).map(k=>[k,k==='language'?(m==='jp'?'日语':'英语'):defaults(k)]))):''
const stamp=JSON.stringify([r.id,input,chain,model.policies[1],outcome.state,outcome.why,message])
return {input,policy,outcome,stamp,chain,message}
}
function checkCase(skillId){
const r=current(),t=def(skillId)
if(!isFitSkill(t)||!r||!cs(r)||!visible(r))return
const started=performance.now(),s=runSnapshot(r,t.id)
if(!s){closePop();return toast('当前权限不可用，请重新确认。')}
const id='RUN-'+(++model.seq),log={id,business:r.id,market:r.shop,actor:model.role,time:clockText(),chain:s.chain,engine:model.policies[1].engine,reason:s.policy.text,state:s.outcome.state,ms:Math.max(1,Math.ceil(performance.now()-started)),adopted:false,stamp:s.stamp}
model.runs.unshift(log);model.runs=model.runs.slice(0,60)
activeRun=id
trace(t,revFor(t,1),'业务查证',r.id+' · '+s.outcome.state+' · '+s.policy.text,'允许')
activeRun=null
const reply=s.outcome.draft||'请核实原始资料后由人工补充。'
pop('安装条件核对 · '+r.id,`<div class="statusbox stack mini">${across('<b>'+s.outcome.state+'</b>'+pill(markets[r.shop]+' · '+(s.input.batch||'批次未知')))}<p>${esc(s.outcome.why)}</p></div>${field('待确认草稿 · '+(s.policy.manual||!s.outcome.draft?'人工复核':'本地模板'),`<textarea id="replyDraft" rows="4" maxlength="450">${esc(reply)}</textarea>`)}<details><summary>查看引用与模板</summary>${pathEvidence(log)}<p>${esc(s.message)}</p></details>${notice(s.policy.text+'。只保存到当前待办，不发送。')}<div id="error" class="redink"></div>`,btn('close','返回','line')+btn('keepReply:'+id,'带回待办','solid','check'))
}
function keepReply(id){
const r=current(),log=model.runs.find(x=>x.id===id),msg=$('replyDraft').value.trim()
if(!msg)return message('请填写待复核内容。')
const t=def(log?.chain[0].id)
const snapshot=r&&visible(r)&&t&&runSnapshot(r,t.id)
if(!snapshot||log.actor!==model.role||log.adopted||snapshot.stamp!==log.stamp)return message('证据、权限或版本已经变化，请重新查证。')
log.adopted=true;log.edited=msg!==(snapshot.outcome.draft||'请核实原始资料后由人工补充。')
model.saved[r.id]={id,msg,skillId:t.id,stamp:log.stamp,actor:model.role}
activeRun=id;trace(t,revFor(t,1),'带回待办',r.id+' · 仅内部草稿','允许');activeRun=null
closePop();render(true);toast('已保存到 '+r.id+'，未发送')
}
function resultFor(r){
const x=model.saved[r.id]
if(!x)return ''
if(!cs(r)||x.actor!==model.role||runSnapshot(r,x.skillId)?.stamp!==x.stamp)return notice('历史草稿需要按当前身份和版本重新核实。')
return `<div class="savedReply">${across('<b>待复核草稿</b>'+btn('runDetail:'+x.id,x.id+' · 依据','txt xs','history'))}<p>${esc(x.msg)}</p><small>仅本机 · 未发送</small></div>`
}
function pathEvidence(log){
return '<div class="chain">'+log.chain.map((x,i)=>across('<span>'+String(i+1).padStart(2,'0')+'　'+esc(x.name)+'</span>'+pill('v'+x.v+(x.source?' · 来源 v'+x.source:'')),'chainRow')).join('')+'</div>'
}


function ticketList(){
return '<div class="stack">'+(model.tickets.length?model.tickets.map(x=>btn('ticket:'+x.id,agent('file-check','yellow')+stack('<strong>'+x.id+' · 订单备注</strong><small>'+x.time+' · 周宁审核</small>','grow mini')+pill(x.state,x.state==='待审批'?'yellow':'mint')+icon('chevron-right'),'lineitem w')).join(''):empty('没有审批请求','从订单备注工具提交演示审批。',admin()?btn('jumpTool:7','查看订单备注','line'):''))+'</div>'
}
function auditView(){
return tabs('logTab',[['all','全部'],['配置','变更'],['允许','允许'],['拒绝','拒绝']],logTab,'seg')+panel(auditItems())
}
function monitorPage(){
const list=model.runs
const pending=model.tickets.filter(x=>x.state==='待审批').length
const counts=[['业务查证',list.length+' 次'],['带回待办',list.filter(x=>x.adopted).length+' 次'],['实际模型费用','未接入'],['待审批',pending+' 项']]
const nav=tabs('monitor',[['runs','业务运行'],['audit','审计记录'],['review','人工审批 '+(pending||'')]],monitorTab,'seg')
return '<div class="counters">'+counts.map(([l,v])=>panel(stack('<small>'+l+'</small><strong>'+v+'</strong>','mini pad18'))).join('')+'</div>'+nav+(monitorTab==='audit'?auditView():monitorTab==='review'?panel(pad(ticketList())):panel(head('最近业务查证',btn('caseDemo','打开客服待办','line xs','headset'))+pad(list.length?list.map(x=>btn('runDetail:'+x.id,agent('workflow','mint')+stack('<b>'+x.id+'　'+x.business+' · '+x.state+'</b><small>'+x.time+' · '+profiles[x.actor][0]+' · '+markets[x.market]+' · '+x.ms+' ms</small>','grow tight')+pill(x.adopted?'已带回':'待复核',x.adopted?'mint':'yellow')+icon('chevron-right'),'lineitem w')).join(''):empty('还没有业务运行','在客服待办中进入安装条件查证，核对后可回查证据。',btn('caseDemo','体验客服查证','solid','play')))+notice('展示本浏览器最近 60 次业务查证与 80 条审计事件。耗时仅统计本机规则处理。')))
}
function viewRun(id){
const x=model.runs.find(i=>i.id===id)
if(!x||(!admin()&&(!current()||current().id!==x.business||x.actor!==model.role||runSnapshot(current(),x.chain[0].id)?.stamp!==x.stamp)))return toast('这次查证已超出可见范围')
pop(x.id+' · '+x.business,pair([['查证结论',x.state],['使用者',profiles[x.actor][0]+' · '+markets[x.market]],['查证时间',x.time],['耗时',x.ms+' ms · 本机规则'],['模型策略',engines[x.engine]],['模型调用','0 次 · 第三方费用未接入'],['处理结果',x.adopted?x.edited?'人工修改后带回':'已带回待办':'尚未采用']])+notice(x.reason)+'<h4>引用的版本</h4>'+pathEvidence(x)+'<h4>关联事件</h4>'+model.logs.filter(l=>l.ticket===id).map(l=>'<span>'+l.stamp+' · '+esc(l.action)+'</span>').join(''),btn('close','关闭','line')+(admin()?btn('batchFor:'+x.chain[0].id,'回放相关样例','solid','play'):''),true)
}



serverTab='services'
function labGuide(){
if(!admin())return pop('业务体验',notice('从待办中选择已授权的安装查证技能，可核实依据并保存待复核草稿。')+btn('caseDemo','打开客户咨询','line'))
const entries=[['matrix','01','连接业务服务','选择合成 API 或 MCP 来源，确认字段变化。'],['jumpTool:8','02','配置技能','核对安装条件查证的资料、必需字段和模板。'],['work:B','03','检查助手范围','切换客服与运营，查看授权差异和执行预算。'],['batchFor:1','04','比较版本','运行库存简报回放，对照 v1 和候选 v2。'],['releaseOne','05','灰度发布','先试跑库存查询，选择客服助手使用 v2。'],['caseDemo','06','完成客服查证','打开安装条件查证，核对资料后将草稿带回待办。'],['monitorRuns','07','追查一次运行','查看所用版本、依据和采用情况。'],['requestNote','08','预演备注审批','提交后切换至周宁，在人工审批中处理。仅生成演示回执。']]
pop('体验 AI 能力中心',entries.map(([act,i,n,txt])=>btn(act,'<b class="green">'+i+'</b>'+stack('<b>'+n+'</b><small>'+txt+'</small>','grow tight')+icon('chevron-right'),'lineitem w')).join('')+notice('每一步都能独立操作。仅使用合成记录，重置可恢复初始演示。'))
}
function labAction(a,k,t){
if(a==='guide'){labGuide();return}
if(a==='checkCase')return checkCase(k)
if(a==='keepReply')return keepReply(k)
if(a==='runDetail')return viewRun(k)
if(reviewActions(a,k)!==false)return
if(!admin())return false
const l=connection(pickedService)
switch(a){
case 'openMatrix':serverTab='matrix';goto('servers');return
case 'debugTab':debugTab=k;render();return
case 'openService':pickedService=k;serverTab='services';goto('servers');if(innerWidth<800)$('inspector')?.scrollIntoView({block:'start'});return
case 'connectNew':changeLink();return
case 'changeLink':changeLink(l);return
case 'storeLink':storeLink(k);return
case 'allocate':{focusId=+k;channel='local';goto('agents');assign();const x=modal.querySelector('[name=granted][value="'+focusId+'"]');if(x&&!x.disabled){x.checked=true;x.dispatchEvent(new Event('change',{bubbles:true}));x.scrollIntoView({block:'nearest'})}return}
case 'probe':l.tested=clockText()+' · '+(l.state==='up'?'模拟正常':'连接已停用');trace({id:0,code:l.title},null,'连通测试',l.tested,l.state==='up'?'允许':'拒绝');render();return
case 'syncSource':diffSource(l.key);return
case 'applySync':if(l.state!=='up')return;l.missing=k==='change'?Object.keys(specFor(linked(l)[0].type).fields)[0]:null;l.rev++;l.last=clockText();traceConn(l,'同步服务定义');toast('已同步，关联试跑需重新检查');return
case 'flipLink':pop(l.state==='up'?'暂停服务连接':'恢复服务连接',pair([['来源',esc(l.title)],['关联能力',linked(l).map(nameOf).join('、')],['关联技能',dependList(l).map(nameOf).join('、')||'无']])+notice('暂停会拦截后续访问。恢复时重新核对现有权限。'),cancel()+btn('execFlip','确认','solid'));return
case 'execFlip':l.state=l.state==='up'?'down':'up';l.tested='待重新测试';traceConn(l,l.state==='up'?'恢复来源':'暂停来源');return
case 'batchFor':focusId=+k;caseView=defaultCase(+k);debugTab='eval';lastBatch=null;goto('export');return
case 'runBatch':runBatch(t);return
case 'releaseOne':focusId=1;client=1;who='cs';where='us';goto('release');return
case 'monitorRuns':monitorTab='runs';goto('logs');return
case 'monitor':monitorTab=k;render();return
case 'policyEdit':editPolicy();return
case 'policySave':{
const max=+$('maxSteps').value,budget=+$('cap').value
if(!Number.isInteger(max)||max<1||max>20||!$('cap').value||!$('cap').validity.valid||!Number.isFinite(budget)||budget<0||budget>100)return message('请检查上限和预算。依赖数 1 至 20，预算 0 至 100 元。')
model.policies[client]={max,budget,engine:$('engine').value,fallback:$('fallback').value,review:$('riskPolicy').value==='review'&&client!==3}
invalidate();trace({id:0,code:clients[client].title},null,'执行策略','依赖上限 '+max+' · 预算 ¥'+budget);closePop();render();toast('助手策略已更新');return}
case 'preset':preset();return
case 'usePreset':assign();for(const x of modal.querySelectorAll('[name=granted]'))if(!x.disabled&&k.split(',').includes(x.value)){x.checked=true;x.dispatchEvent(new Event('change',{bubbles:true}))}return
case 'requestNote':startApproval();return
case 'submitNote':{
const memo=$('memo').value.trim()
if(!memo)return message('请填写备注。')
if(model.tickets.some(a=>a.state==='待审批'&&a.memo===memo))return message('此申请已在等待审批。')
if(model.role!=='op'||!model.policies[1].review)return
const x={memo,v:def(7).rev.v,time:clockText(),generation:model.generation,state:'待审批',id:'AP-'+(++model.seq)}
model.tickets.unshift(x);trace(def(7),def(7).rev,'提交审批',x.id+' · 合成备注');monitorTab='review';goto('logs');return}
case 'proofSwap':client=+k;who=clients[client].roles[0];where='us';render();return
case 'page':if(k==='export')caseView=defaultCase(t.id);if(k==='logs')monitorTab='runs';return false
default:return false
}}


fromHash()
