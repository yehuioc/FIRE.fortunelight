/* Local management view. Reads never refill a user's draft or write ledger entries. */
(function (root, factory) {
  const view = factory();
  if (typeof module === 'object' && module.exports) module.exports = view;
  else root.FortuneManagement = view;
})(typeof window === 'undefined' ? globalThis : window, function () {
  'use strict';
  const esc = value => String(value ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
  const known = n => n !== null && n !== undefined && n !== '' && Number.isFinite(Number(n));
  const number = n => known(n) ? Number(n).toLocaleString('zh-CN', {maximumFractionDigits:2}) : '暂无数据';
  const money = n => known(n) ? '¥' + Number(n).toLocaleString('zh-CN', {minimumFractionDigits:2, maximumFractionDigits:2}) : '暂无数据';
  const percent = n => known(n) ? `${Number(n)>0?'+':''}${number(n)}%` : '暂无可比数据';
  const days = n => known(n) ? `${number(n)} 天` : '暂无数据';
  const seconds = n => known(n) ? `${number(n)} 秒` : '未上报';
  const range = r => r?.start && r?.end ? `${r.start} 至 ${r.end}` : '暂无周期数据';
  const metric = (label, value, detail='') => `<div><span>${esc(label)}</span><strong>${esc(value)}</strong>${detail?`<small>${esc(detail)}</small>`:''}</div>`;
  const list = (rows, fallback) => rows?.length ? '<ul class="observation-list">'+rows.map(x=>`<li>${esc(x)}</li>`).join('')+'</ul>' : `<p class="note">${esc(fallback)}</p>`;
  const sourceNames = {wechat:'微信',alipay:'支付宝',bank:'银行'};
  const statusNames = {matched:'自动匹配',manual:'人工匹配',missing:'未找到',suspected:'疑似',duplicate:'重复',excluded:'未纳入支出'};
  function guessSource(name) { return /微信|wechat|weixin/i.test(name) ? 'wechat' : /支付宝|alipay/i.test(name) ? 'alipay' : 'bank'; }
  function validateFiles(files) {
    if (!files.length) throw new Error('请先选择官方账单文件。');
    if (files.length>12) throw new Error('一次最多选择 12 个账单文件。');
    if (files.reduce((n,f)=>n+f.size,0)>45*1024*1024) throw new Error('所选账单合计超过 45 MiB，请分批核对。');
    if (files.some(f=>!f.size)) throw new Error('所选文件中有空文件，请检查导出结果。');
  }
  function snapshotBody(values) {
    const body = {date:values.date};
    if (!/^\d{4}-\d{2}-\d{2}$/.test(body.date)) throw new Error('请填写有效的快照日期。');
    for (const key of ['assets','debt','available']) {
      if (!known(values[key]) || Number(values[key])<0) throw new Error('请填写实际资产、负债与可动用余额；确为零时填 0。');
      body[key] = values[key]; // Preserve decimal strings for the backend's cent conversion.
    }
    if (Number(body.available)>Number(body.assets)) throw new Error('可动用余额不能大于总资产。');
    return body;
  }
  function fileBase64(file) {
    return new Promise((resolve,reject)=>{
      const reader = new FileReader();
      reader.onerror = ()=>reject(new Error('无法读取账单文件，请重新选择。'));
      reader.onabort = ()=>reject(new Error('账单读取已取消。'));
      reader.onload = ()=>resolve(String(reader.result).split(',')[1]);
      reader.readAsDataURL(file);
    });
  }
  class Controller {
    constructor({document, api, today, notify=()=>{}, confirm=()=>false, onRefresh=async()=>{}, readFile=fileBase64}) {
      Object.assign(this, {document,api,today,notify,confirm,onRefresh,readFile});
      this.data=null; this.request=0; this.files=[]; this.reconciliation=null; this.resultOffset=0; this.snapshotBusy=false; this.reconcileBusy=false;
    }
    $(id) { return this.document.querySelector('#'+id); }
    html(id, value) { this.$(id).innerHTML=value; }
    text(id, value) { this.$(id).textContent=value; }
    failure(error) { this.text('management-error',error.message || String(error));this.$('management-error').hidden=false; }
    safe(fn) { return async event=>{ this.$('management-error').hidden=true; try { await fn(event); } catch(error) { this.failure(error); } }; }
    init() {
      this.$('snapshot-date').value=this.today();this.$('snapshot-date').max=this.today();
      this.$('refresh-management').addEventListener('click',this.safe(async()=>{await this.onRefresh();await this.reload();}));
      this.$('snapshot-form').addEventListener('submit',this.safe(e=>this.saveSnapshot(e)));
      this.$('reset-snapshot').addEventListener('click',()=>this.resetSnapshot());
      this.$('reconcile-files').addEventListener('change',this.safe(e=>this.selectFiles(e)));
      this.$('reconcile-form').addEventListener('submit',this.safe(e=>this.runReconcile(e)));
      this.$('page-management').addEventListener('click',this.safe(async e=>{
        const b=e.target.closest('button');if(!b)return;
        if(b.dataset.snapshotEdit)this.editSnapshot(b.dataset.snapshotEdit);
        if(b.dataset.snapshotDelete)await this.deleteSnapshot(b.dataset.snapshotDelete);
        if(b.dataset.reconcilePage){this.resultOffset=Math.max(0,this.resultOffset+Number(b.dataset.reconcilePage)*100);this.renderReconciliation();}
      }));
      this.$('page-management').addEventListener('change',e=>{
        if(e.target.id==='reconcile-filter'){this.resultOffset=0;this.renderReconciliation(e.target.value);}
        if(e.target.id==='reconcile-since' || e.target.id==='reconcile-until' || e.target.dataset.reconcileSource!==undefined)this.invalidateReconciliation();
      });
    }
    async reload() {
      const key=++this.request;
      try {
        const data=await this.api('/management');if(key!==this.request)return false;
        this.data=data;this.$('management-load-error').hidden=true;this.render();
        this.text('management-updated',`最近读取 ${new Date().toLocaleTimeString('zh-CN')} · 约每 15 秒刷新；填写中的内容会保留。`);
        return true;
      } catch(error) {
        if(key!==this.request)return false;
        this.text('management-load-error','经营观察读取失败：'+error.message+' 请确认本地服务运行后刷新。');this.$('management-load-error').hidden=false;
        this.text('management-updated',this.data?'显示上次成功读取的观察，当前数据可能已变化。':'经营观察尚未取得数据。');
        this.html('management-home','<p class="notice">经营观察暂时不可用，点击“经营与运行”查看并重试。</p>');
        return false;
      }
    }
    render() {
      const d=this.data,h=d.health || {},w=d.week || {},m=d.month || {};
      const receiver={disabled:'尚未启用手机接收',listening:'电脑正在接收',unavailable:'电脑接收不可用'}[h.receiver] || '接收状态未知';
      const heartbeat=h.last_seen ? new Date(h.last_seen).toLocaleString('zh-CN',{hour12:false}) : '尚未收到手机心跳';
      this.html('management-home',list(d.alerts?.slice(0,2),'暂无已报告异常；这不代表未上报的状态正常。')+
        '<div class="brief-metrics">'+metric('上周消费',money(w.expense),percent(w.change_pct)+' · 对比前四周均值')+metric('上月结余',money(m.net),range(m))+metric('可动用缓冲',days(d.runway_days),'按最近快照与上月已记录支出粗估')+'</div>'+`<p class="note">${esc(receiver)} · ${esc(h.last_seen?'最近心跳 '+heartbeat:heartbeat)}</p>`);
      this.html('management-alerts',list(d.alerts,'暂无已报告异常；缺失的手机状态仍需等待上报。'));
      this.html('management-health',metric('电脑接收',receiver)+metric('最近手机心跳',heartbeat)+metric('最近入账日期',h.last_entry || '暂无入账')+
        metric('手机待核对',known(h.pending)?`${number(h.pending)} 笔`:'未上报')+metric('手机待同步',known(h.queued)?`${number(h.queued)} 笔`:'未上报')+
        metric('最近连续观测',days(h.continuous_days),'截至昨日 · 30 天目标')+metric('完整日无人操作最长连续',days(h.unattended_days),'近 30 天 · 7 天目标')+
        metric('近 30 天有心跳',days(h.observed_days))+metric('今天手机前台操作',seconds(h.review_seconds),'目标每天 ≤ 30 秒 · 不含通知回复')+
        metric('近 30 天前台超过 30 秒',days(h.over_limit_days))+metric('近 30 天前台单日最多',seconds(h.max_seconds))+
        metric('近 30 天有通知回复',days(h.reply_days))+metric('今天手机已核对遗漏',h.checked_today===true?'已确认':h.checked_today===false?'尚未确认':'未上报'));
      this.text('management-week-range',range(w));this.text('management-month-range',range(m));
      this.html('management-week',metric('已记录支出',money(w.expense))+metric('前四周周均支出',money(w.average))+metric('相对周均变化',percent(w.change_pct))+metric('收支发生天数',days(w.record_days)));
      this.html('management-categories',w.categories?.length?'<div class="management-category-list">'+w.categories.map(c=>`<div class="split"><span>${esc(c.name)}</span><strong>${esc(money(c.amount))}</strong></div>`).join('')+'</div>':'<p class="note">暂无可用的分类消费数据。</p>');
      this.html('management-month',metric('收入',money(m.income),percent(m.income_change_pct)+' · 环比')+metric('支出',money(m.expense),percent(m.expense_change_pct)+' · 环比')+metric('结余',money(m.net))+metric('结余率',known(m.savings_pct)?number(m.savings_pct)+'%':'暂无数据')+metric('已记录日均支出',money(m.daily_cost))+metric('月末净资产变化',money(m.net_worth_change))+metric('收支发生天数',days(m.record_days)));
      this.html('management-recurring',d.recurring?.length?d.recurring.map(r=>`<div class="transaction"><div class="transaction-info"><strong>${esc(r.name)}</strong><small>出现 ${esc(number(r.count))} 次 · 最近 ${esc(r.last || '未知')}</small></div><span class="transaction-amount">${esc(money(r.amount))}</span></div>`).join(''):'<p class="note">暂无足够记录识别重复发生的支出。</p>');
      this.html('management-advice',list(d.advice,'先积累完整记录，再按自己的生活优先级调整。'));
      this.text('management-runway','按已记录支出估算的可动用缓冲：'+days(d.runway_days));
      this.renderSnapshots(); // Deliberately never refill snapshot inputs here.
    }
    renderSnapshots() {
      const rows=this.data?.snapshots || [];
      this.html('management-snapshots',rows.length?'<table><caption class="note">已保存快照 · 金额单位元</caption><thead><tr><th>日期</th><th>总资产</th><th>总负债</th><th>净资产</th><th>可动用</th><th>操作</th></tr></thead><tbody>'+rows.map(r=>`<tr><td>${esc(r.date)}</td><td>${esc(money(r.assets))}</td><td>${esc(money(r.debt))}</td><td>${esc(money(r.net_worth))}</td><td>${esc(money(r.available))}</td><td><div class="snapshot-actions"><button data-snapshot-edit="${esc(r.date)}">修正</button><button data-snapshot-delete="${esc(r.date)}">删除</button></div></td></tr>`).join('')+'</tbody></table>':'<p class="empty">还没有资产快照。填写实际余额后再观察变化。</p>');
    }
    resetSnapshot() {
      this.$('snapshot-form').reset();this.$('snapshot-date').value=this.today();this.text('snapshot-editing','');this.text('save-snapshot','保存快照');
    }
    editSnapshot(date) {
      if(this.snapshotBusy)return;
      const row=this.data?.snapshots?.find(r=>r.date===date);if(!row)return;
      for(const key of ['date','assets','debt','available'])this.$('snapshot-'+key).value=row[key] ?? '';
      this.text('snapshot-editing',`正在修正 ${date}；同一天保存会覆盖原快照。`);this.text('save-snapshot','保存修正');this.$('snapshot-date').focus();
    }
    async saveSnapshot(event) {
      event.preventDefault();if(this.snapshotBusy)return;
      const values=Object.fromEntries(['date','assets','debt','available'].map(k=>[k,this.$('snapshot-'+k).value]));
      const body=snapshotBody(values);this.snapshotBusy=true;this.$('snapshot-fields').disabled=true;
      try {
        await this.api('/management/snapshots','POST',body);this.resetSnapshot();
        const fresh=await this.reload();this.notify('资产快照已保存',fresh?'已更新净资产与可动用缓冲。':'观察刷新失败，请稍后重试；无需重复保存。');
      } finally { this.snapshotBusy=false;this.$('snapshot-fields').disabled=false; }
    }
    async deleteSnapshot(date) {
      if(this.snapshotBusy || !this.confirm(`删除 ${date} 的资产快照？交易账本不受影响。`))return;
      this.snapshotBusy=true;this.$('snapshot-fields').disabled=true;
      try { await this.api('/management/snapshots/'+encodeURIComponent(date),'DELETE');await this.reload();this.notify('快照已删除','交易账本没有改变。'); }
      finally {this.snapshotBusy=false;this.$('snapshot-fields').disabled=false;}
    }
    invalidateReconciliation() {
      this.reconciliation=null;this.resultOffset=0;
      this.html('reconcile-result','<p class="note">输入已变化，请重新运行只读对账。</p>');
    }
    selectFiles(event) {
      if(this.reconcileBusy)return;
      this.files=[];this.$('run-reconcile').disabled=true;this.html('reconcile-file-list','');this.invalidateReconciliation();
      const files=Array.from(event.target.files || []);if(!files.length)return;
      validateFiles(files);this.files=files;
      this.html('reconcile-file-list',files.map((f,i)=>`<div class="reconcile-file"><span>${esc(f.name)} <small class="muted">${(f.size/1024).toFixed(1)} KiB</small></span><label>账单来源<select id="reconcile-source-${i}" data-reconcile-source="${i}" aria-label="${esc(f.name)} 的账单来源">${Object.entries(sourceNames).map(([key,name])=>`<option value="${key}" ${guessSource(f.name)===key?'selected':''}>${name}</option>`).join('')}</select></label></div>`).join(''));
      this.$('run-reconcile').disabled=false;
    }
    async runReconcile(event) {
      event.preventDefault();if(this.reconcileBusy)return;validateFiles(this.files);
      const since=this.$('reconcile-since').value || null,until=this.$('reconcile-until').value || null;
      if(since && until && since>until)throw new Error('起始日期不能晚于结束日期。');
      const inputs=this.files.map((file,i)=>({file,source:this.$('reconcile-source-'+i).value}));
      this.reconcileBusy=true;this.$('reconcile-fields').disabled=true;this.reconciliation=null;
      this.html('reconcile-result','<p class="notice" role="status">正在读取并核对所选账单，账本不会改变…</p>');
      try {
        const files=[];for(const {file,source} of inputs)files.push({name:file.name,source,content:await this.readFile(file)});
        this.reconciliation=await this.api('/management/reconcile','POST',{files,since,until});this.resultOffset=0;this.renderReconciliation();
      } catch(error) {this.html('reconcile-result','<p class="notice">本次对账未完成，未取得本次结果。账本没有改变。</p>');throw error;}
      finally {this.reconcileBusy=false;this.$('reconcile-fields').disabled=false;}
    }
    renderReconciliation(filter=this.$('reconcile-filter')?.value || 'issues') {
      const r=this.reconciliation;if(!r)return;
      const s=r.summary || {},scope=r.scope || {};
      const rows=(r.rows || []).filter(x=>filter==='all' || (filter==='issues'?['missing','suspected','duplicate'].includes(x.status):x.status===filter));
      this.resultOffset=Math.min(this.resultOffset,Math.max(0,Math.floor((rows.length-1)/100)*100));
      const current=rows.slice(this.resultOffset,this.resultOffset+100);
      const options={issues:'待核查：未找到 / 疑似 / 重复',all:'全部记录',matched:'自动匹配',manual:'人工匹配',excluded:'未纳入支出'};
      this.html('reconcile-result',`<h3 class="reconcile-heading">${s.passed?'本次样本达到对账目标':'本次样本尚未达到对账目标'}</h3><p class="note">${esc(scope.description || '仅核对本次上传账单的可用记录')} · ${esc(scope.since || '账单起始')} 至 ${esc(scope.until || '账单结束')} · ${esc((scope.sources || []).map(x=>sourceNames[x] || x).join(' / '))}</p>`+
        '<div class="management-metrics">'+metric('自动覆盖率',known(s.coverage_percent)?number(s.coverage_percent)+'%':'暂无数据','目标 ≥ 95% · 人工匹配不计入')+metric('官方支出',number(s.official_expenses))+metric('自动匹配',number(s.automatic_matched))+metric('人工匹配',number(s.manual_matched))+metric('未找到',number(s.missing))+metric('疑似',number(s.suspected))+metric('重复组',number(s.duplicate_groups),'目标 0 组')+'</div>'+list(r.warnings,'没有额外解析警告。')+
        (r.errors?.length?'<div class="notice"><strong>存在解析错误，不能据此完成样本验收</strong>'+list(r.errors.map(e=>`${e.file || '文件'}${e.row?' 第 '+e.row+' 行':''}：${e.reason}`),'')+'</div>':'')+
        (r.duplicates?.length?'<details open><summary>重复线索 · 需要核查</summary>'+list(r.duplicates.map(x=>`${x.reason}；账本 ${x.transaction_ids?.join(', ') || '无关联'}；手机回执 ${x.phone_ids?.join(', ') || '无关联'}`),'')+'</details>':'')+
        '<label>查看结果<select id="reconcile-filter">'+Object.entries(options).map(([key,name])=>`<option value="${key}" ${filter===key?'selected':''}>${name}</option>`).join('')+'</select></label>'+
        (current.length?'<div class="table-scroll"><table><thead><tr><th>日期 / 来源</th><th>商户 / 原始行</th><th>金额</th><th>匹配结果</th><th>依据</th></tr></thead><tbody>'+current.map(x=>`<tr><td>${esc(x.occurred_on || '未知日期')}<small class="table-note">${esc(sourceNames[x.source] || x.source)}</small></td><td>${esc(x.merchant || '未提供商户')}<small class="table-note">${esc(x.file)} · 第 ${esc(x.row)} 行</small></td><td>${esc(known(x.amount_cents)?money(Number(x.amount_cents)/100):'暂无数据')}</td><td>${esc(statusNames[x.status] || x.status)}</td><td>${esc(x.reason)}${x.transaction_ids?.length?`<small class="table-note">账本记录 ${esc(x.transaction_ids.join(', '))}</small>`:''}</td></tr>`).join('')+'</tbody></table></div>':'<p class="note">当前筛选没有记录。没有待核查项也不代表全部样本已通过，请结合自动覆盖率与解析错误判断。</p>')+
        `<div class="pagination"><button data-reconcile-page="-1" ${this.resultOffset===0?'disabled':''}>上一页</button><span>${Math.floor(this.resultOffset/100)+1} / ${Math.max(1,Math.ceil(rows.length/100))} · 筛选后 ${rows.length} 条</span><button data-reconcile-page="1" ${this.resultOffset+100>=rows.length?'disabled':''}>下一页</button></div><p class="note">本次对账全程只读。请在完整账本核对事实后修正；自动覆盖率不推及未上传的账单、账户或日期。</p>`);
    }
  }
  return {Controller, money, number, percent, snapshotBody, validateFiles, guessSource};
});
