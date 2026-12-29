/* No browser automation. Exercise actual view handlers with a minimal DOM consumer. */
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const {Controller,money,percent,snapshotBody,validateFiles,guessSource} = require('../frontend/management.js');
const html = fs.readFileSync(path.join(__dirname,'../frontend/index.html'),'utf8');
const tick = () => new Promise(resolve=>setImmediate(resolve));
const deferred = () => { let resolve,reject;const promise=new Promise((a,b)=>{resolve=a;reject=b;});return {promise,resolve,reject}; };
class Element {
  constructor(id='') {this.id=id;this.value='';this.textContent='';this._html='';this.hidden=false;this.disabled=false;this.listeners={};this.style={setProperty(){}};this.dataset={};this.options=[];this.classList={add(){},remove(){},toggle(){}};}
  set innerHTML(v) {this._html=v;this.options=[...v.matchAll(/<option value="([^"]*)"[^>]*>(.*?)<\/option>/g)].map(x=>({value:x[1],textContent:x[2]}));}
  get innerHTML() {return this._html;}
  addEventListener(name,fn){(this.listeners[name]??=[]).push(fn);}
  async emit(name,event={}){for(const fn of this.listeners[name] || [])await fn({target:this,preventDefault(){},...event});}
  setAttribute(){} focus(){} scrollIntoView(){} contains(node){return node===this;} remove(){}
  querySelector(){return null;} close(){this.open=false;} showModal(){this.open=true;}
}
class Document {
  constructor(){this.nodes={};this.listeners={};this.documentElement=new Element();this.body=new Element();this.hidden=false;for(const [,id] of html.matchAll(/\bid="([^"]+)"/g))this.nodes['#'+id]=new Element(id);}
  querySelector(selector){if(selector==='dialog[open]')return null;return this.nodes[selector]??=new Element(selector);}
  querySelectorAll(){return [];}
  addEventListener(name,fn){(this.listeners[name]??=[]).push(fn);}
  createElement(){return new Element();}
}
const empty = () => ({today:'2026-12-12',revision:1,health:{receiver:'disabled',last_seen:null,last_entry:null,pending:null,queued:null,observed_days:0,continuous_days:0,unattended_days:0,review_seconds:null,max_seconds:null,over_limit_days:0,reply_days:0,checked_today:null},week:{start:'2026-11-30',end:'2026-12-06',expense:null,average:null,change_pct:null,record_days:0,categories:[]},month:{start:'2026-11-01',end:'2026-11-30',income:null,expense:null,net:null,savings_pct:null,income_change_pct:null,expense_change_pct:null,daily_cost:null,net_worth_change:null,record_days:0},runway_days:null,snapshots:[],recurring:[],alerts:[],advice:[]});
const statement = () => ({summary:{official_expenses:2,automatic_matched:1,manual_matched:1,missing:0,suspected:0,duplicate_groups:0,coverage_percent:50,coverage_target:95,duplicate_target:0,passed:false},rows:[{source:'wechat',file:'微信.csv',row:3,occurred_on:'2026-11-01',merchant:'<img src=x onerror=alert(1)>',amount_cents:12345,status:'manual',reason:'仅人工匹配',transaction_ids:[4]}],duplicates:[],warnings:['仅当前样本'],errors:[],scope:{read_only:true,since:'2026-11-01',until:'2026-11-30',sources:['wechat'],description:'本次样本'}});
async function main(){
  assert.equal(money(null),'暂无数据');assert.equal(money(undefined),'暂无数据');assert.equal(money(0),'¥0.00');assert.equal(percent(null),'暂无可比数据');assert.equal(percent(0),'0%');
  assert.equal(guessSource('2026微信.csv'),'wechat');assert.equal(guessSource('Alipay.csv'),'alipay');assert.equal(guessSource('招商.csv'),'bank');
  assert.throws(()=>snapshotBody({date:'2026-12-12',assets:'',debt:'0',available:'0'}),/实际/);
  assert.throws(()=>snapshotBody({date:'2026-12-12',assets:'100',debt:'0',available:'101'}),/不能大于/);
  assert.throws(()=>validateFiles(Array.from({length:13},()=>({size:1}))),/12/);
  assert.throws(()=>validateFiles([{size:46*1024*1024}]),/45/);
  assert.throws(()=>validateFiles([{size:0}]),/空文件/);
  const document=new Document(),calls=[],notifications=[];let data=empty(),requestImpl;
  const api=async(route,method='GET',body)=>{calls.push({route,method,body});return requestImpl?requestImpl(route,method,body):structuredClone(data);};
  const view=new Controller({document,api,today:()=> '2026-12-12',notify:(...a)=>notifications.push(a),confirm:()=>true,readFile:async()=> 'YWJj'});
  document.querySelector('#snapshot-form').reset=()=>{for(const key of ['date','assets','debt','available'])document.querySelector('#snapshot-'+key).value='';};
  view.init();await view.reload();
  assert.match(document.querySelector('#management-home').innerHTML,/暂无数据/);assert.doesNotMatch(document.querySelector('#management-month').innerHTML,/¥0\.00/);
  assert.match(document.querySelector('#management-health').innerHTML,/未上报/);
  const setDraft=values=>Object.entries(values).forEach(([k,v])=>document.querySelector('#snapshot-'+k).value=v);
  setDraft({date:'2026-11-30',assets:'10000.29',debt:'2000',available:'5000'});
  data.snapshots=[{date:'2026-11-30',assets:8000,debt:2000,available:4000,net_worth:6000}];data.alerts=['<script>bad()</script>'];await view.reload();
  assert.equal(document.querySelector('#snapshot-assets').value,'10000.29');assert.match(document.querySelector('#management-alerts').innerHTML,/&lt;script&gt;/);
  assert.doesNotMatch(document.querySelector('#management-alerts').innerHTML,/<script>/);
  await document.querySelector('#snapshot-form').emit('submit');
  const saved=calls.find(c=>c.route==='/management/snapshots');
  assert.deepEqual(saved.body,{date:'2026-11-30',assets:'10000.29',debt:'2000',available:'5000'});assert.equal(saved.method,'POST');assert.equal(document.querySelector('#snapshot-assets').value,'');
  view.editSnapshot('2026-11-30');assert.equal(document.querySelector('#snapshot-assets').value,8000);assert.match(document.querySelector('#snapshot-editing').textContent,/修正/);
  await view.deleteSnapshot('2026-11-30');assert(calls.some(c=>c.method==='DELETE' && c.route.endsWith('/2026-11-30')));
  // Network errors retain drafts and are visible, rather than turning unknown data into zero.
  setDraft({assets:'7000'});requestImpl=async()=>{throw new Error('offline');};assert.equal(await view.reload(),false);assert.equal(document.querySelector('#snapshot-assets').value,'7000');assert.equal(document.querySelector('#management-load-error').hidden,false);
  requestImpl=null;await view.reload();assert.equal(document.querySelector('#management-load-error').hidden,true);
  // A slow older read cannot overwrite a newer observation.
  const older=deferred(),newer=deferred();let count=0;requestImpl=()=>++count===1?older.promise:newer.promise;
  const oldRead=view.reload(),newRead=view.reload();newer.resolve({...empty(),alerts:['new']});await newRead;older.resolve({...empty(),alerts:['old']});await oldRead;
  assert.deepEqual(view.data.alerts,['new']);requestImpl=null;
  document.querySelector('#reconcile-files').files=[{name:'微信账单.csv',size:20}];await document.querySelector('#reconcile-files').emit('change');document.querySelector('#reconcile-source-0').value='wechat';
  document.querySelector('#reconcile-since').value='2026-11-01';document.querySelector('#reconcile-until').value='2026-11-30';
  requestImpl=async(route)=>{assert.equal(route,'/management/reconcile');return statement();};
  await document.querySelector('#reconcile-form').emit('submit');
  const reconciled=calls.at(-1);assert.equal(reconciled.method,'POST');assert.deepEqual(reconciled.body,{files:[{name:'微信账单.csv',source:'wechat',content:'YWJj'}],since:'2026-11-01',until:'2026-11-30'});
  assert.match(document.querySelector('#reconcile-result').innerHTML,/尚未达到/);assert.match(document.querySelector('#reconcile-result').innerHTML,/50%/);
  view.renderReconciliation('all');assert.match(document.querySelector('#reconcile-result').innerHTML,/¥123\.45/);assert.match(document.querySelector('#reconcile-result').innerHTML,/&lt;img/);
  requestImpl=async()=>{throw new Error('bad file');};await document.querySelector('#reconcile-form').emit('submit');assert.equal(view.reconciliation,null);assert.match(document.querySelector('#reconcile-result').innerHTML,/未取得本次结果/);assert.doesNotMatch(document.querySelector('#reconcile-result').innerHTML,/50%/);
  // The in-flight guard prevents duplicate work; input changes invalidate old sample results.
  const pending=deferred();requestImpl=()=>pending.promise;
  const first=document.querySelector('#reconcile-form').emit('submit');await tick();const before=calls.length;await document.querySelector('#reconcile-form').emit('submit');assert.equal(calls.length,before);pending.resolve(statement());await first;
  await document.querySelector('#page-management').emit('change',{target:document.querySelector('#reconcile-since')});assert.equal(view.reconciliation,null);assert.match(document.querySelector('#reconcile-result').innerHTML,/输入已变化/);
  // The existing application actually invokes scheduled reads without changing the entry draft.
  const appDoc=new Document();let revision=1,appDay='2026-12-12T12:00:00+08:00';const timers=[],appCalls=[];
  class AppDate extends Date {constructor(...args){super(...(args.length?args:[appDay]));}}
  const state=()=>({settings:{home_module_order:['overview','life','habits','entry']},stats:{future_cells:100,freedom_days_exact:10,tracking_days:2},version:'test',opening_balance:0,transactions:[],presets:[],revision,habits:{weekly_review:{available:false},grid:[],achievements:[],frequent_presets:[]},categories:{uncategorized:'未分类'},natures:{unset:'未设定'}});
  const context={document:appDoc,console,Date:AppDate,URLSearchParams,history:{replaceState(){}},location:{hash:''},crypto:require('node:crypto').webcrypto,matchMedia:()=>({matches:true}),ResizeObserver:class{observe(){}},requestAnimationFrame:fn=>fn(),setInterval:fn=>timers.push(fn),setTimeout:()=>1,clearTimeout(){},confirm:()=>true,fetch:async route=>{appCalls.push(route);return {ok:true,text:async()=>JSON.stringify(route==='/api/state'?state():empty())};}};
  context.window={FortuneManagement:{Controller},RitualAudio:class{setMuted(){}},LifeGrid:class{showView(){}pause(){}mount(){}setTheme(){}setData(){}resize(){}},addEventListener(){},scrollTo(){}};
  vm.runInNewContext(fs.readFileSync(path.join(__dirname,'../frontend/app.js'),'utf8'),context);
  await tick();await tick();
  appDoc.querySelector('#tx-amount').value='42.29';appDoc.querySelector('#tx-note').value='unsaved lunch';appDoc.querySelector('#tx-preset').value='draft-preset';
  appDoc.activeElement=appDoc.querySelector('#entry-form');revision=2;await timers[0]();
  assert.equal(appDoc.querySelector('#tx-amount').value,'42.29');assert.equal(appDoc.querySelector('#tx-note').value,'unsaved lunch');assert.equal(appDoc.querySelector('#tx-preset').value,'draft-preset');assert(appCalls.filter(x=>x==='/api/state').length>=2);
  assert.equal(appDoc.querySelector('#error-banner').textContent,'');
  appDay='2026-12-13T12:00:00+08:00';await timers[0]();
  assert.equal(appDoc.querySelector('#tx-date').value,'2026-12-12');assert.equal(appDoc.querySelector('#tx-date').max,'2026-12-13');assert.equal(appDoc.querySelector('#snapshot-date').value,'2026-12-13');
  appDoc.querySelector('#tx-date').value='2026-12-13';appDoc.querySelector('#tx-amount').value='';appDoc.querySelector('#tx-note').value='';appDay='2026-12-14T12:00:00+08:00';await timers[0]();
  assert.equal(appDoc.querySelector('#tx-date').value,'2026-12-14');
  console.log('PASS management handlers: missing values, escaping, snapshots, read-only samples, failed/stale reads, draft preservation, scheduled application refresh.');
}
main().catch(error=>{console.error(error);process.exitCode=1;});
