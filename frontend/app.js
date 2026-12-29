/* Fortune Light desktop controller. SQLite owns truth; animations never write it. */
(() => {
  'use strict';
  const $ = s => document.querySelector(s);
  const $$ = s => [...document.querySelectorAll(s)];
  const esc = value => String(value ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
  const money = n => '¥' + Number(n || 0).toLocaleString('zh-CN', {minimumFractionDigits:2, maximumFractionDigits:2});
  const integer = n => Number(n || 0).toLocaleString('zh-CN');
  const iso = (d = new Date()) => `${d.getFullYear()}-${String(d.getMonth()+1).padStart(2,'0')}-${String(d.getDate()).padStart(2,'0')}`;
  const today = () => iso();
  const yesterday = () => { const d = new Date(); d.setDate(d.getDate()-1); return iso(d); };
  let S = null, busy = false, page = 'home', txType = 'expense', editId = null, historyOffset = 0;
  let historyRows = [], historyTotal = 0, analysisRequest = 0, historyRequest = 0;
  let pendingEntry = null, restoreDocument = null, restorePreview = null, order = [], dormant = {};
  let onboardingStep = 0, onboardingAppearance = {}, lastDay = today(), stateRequest = 0, backgroundBusy = false, management;
  let ritualGrid, activeRitual = null, stageUnavailable = false;
  let phoneBaseline = false, catchUpSilently = false, backgroundPending = false;
  const phoneQueue = [], seenPhoneEvents = new Set();
  const motion = matchMedia('(prefers-reduced-motion: reduce)');
  const moduleNames = {overview:'自由概览',life:'人生方格',habits:'最近记录',entry:'记一笔真实的账'};
  const switchNames = {sound_enabled:'仪式声音',ritual_enabled:'点亮 / 熄灭仪式',inline_tips_enabled:'记账区简短说明',freedom_delta_hint:'小数自由天数提示',habit_center:'记录中心活动统计',achievements_enabled:'成就',quick_entry_enabled:'最近常用快捷入口',missed_prompt_enabled:'温和漏记提示',weekly_review_enabled:'每周回顾提醒灯'};
  const audio = new window.RitualAudio();
  let grid;
  function gridUnavailable() {
    grid?.pause();
    grid = undefined;
    $('#grid-empty').textContent = '当前浏览器无法绘制方格，账本与统计仍可使用。';
    $('#grid-empty').hidden = false;
  }
  try {
    grid = new window.LifeGrid($('#grid'));
    grid.onDrawError = gridUnavailable;
    grid.onView = (mode,size,offset) => {
      const date = new Date();
      const day = iso(date);
      date.setDate(date.getDate()+(mode==='manual'?offset:Math.max(0,grid.litCount-1)));
      $('#grid-position').textContent = mode==='all' ? '完整人生' : mode==='manual' ? '中心 · '+iso(date)
        : !grid.futureCells ? '已到目标日期' : '今天 '+day+(grid.litCount ? ' · 亮至 '+iso(date) : ' · 暂无亮灯');
    };
    grid.showView();
    grid.mount();
  } catch (_) { gridUnavailable(); }

  async function api(path, method = 'GET', body) {
    const response = await fetch('/api' + path, {method, headers:body === undefined ? {} : {'Content-Type':'application/json'}, body:body === undefined ? undefined : JSON.stringify(body), cache:'no-store'});
    const text = await response.text();
    let result;
    try { result = JSON.parse(text); } catch (_) { throw new Error('服务未返回有效数据，请检查本地服务是否仍在运行。'); }
    if (!response.ok) {
      let detail = result.detail || '操作未完成';
      if (Array.isArray(detail)) detail = detail.map(x => x.msg).join('；');
      throw new Error(String(detail));
    }
    return result;
  }
  function clearError() { $('#error-banner').hidden = true; $$('.form-error').forEach(x => x.remove()); }
  function reportError(error) {
    const message = error.message || String(error);
    const dialog = $$('dialog[open]').at(-1);
    if (dialog) {
      dialog.querySelector('.form-error')?.remove();
      const block = document.createElement('p'); block.className = 'form-error notice'; block.setAttribute('role','alert'); block.textContent = message; dialog.prepend(block); block.scrollIntoView({block:'nearest'});
    } else { $('#error-banner').textContent = message; $('#error-banner').hidden = false; }
  }
  const safe = fn => async event => { clearError(); try { await fn(event); } catch (error) { reportError(error); } };
  function toast(title, detail = '') {
    $('#toast').innerHTML = `<strong>${esc(title)}</strong>${detail ? `<span>${esc(detail)}</span>` : ''}`;
    $('#toast').hidden = false; clearTimeout(toast.timer); toast.timer = setTimeout(() => $('#toast').hidden = true, 9500);
  }
  function closeDialogs() { $$('dialog[open]').forEach(d => d.close()); }
  function dialogOpen(id) { clearError(); stopRitual(); if (!$(id).open) $(id).showModal(); }
  function options(select, labels, first) {
    select.innerHTML = (first === undefined ? '' : `<option value="">${esc(first)}</option>`) + Object.entries(labels).map(([id,label]) => `<option value="${esc(id)}">${esc(label)}</option>`).join('');
  }
  function appearance(s) {
    document.documentElement.dataset.theme = s.theme || 'midnight';
    document.documentElement.style.setProperty('--scale', (Number(s.font_scale) || 100) / 100);
    document.documentElement.style.setProperty('--font', s.font_family === 'serif' ? '"Songti SC",SimSun,Georgia,serif' : 'system-ui,-apple-system,"Segoe UI","Microsoft YaHei",sans-serif');
    audio.setMuted(!s.sound_enabled); grid?.setTheme(s.theme);
  }
  function advanceDay() {
    const current=today();if(current===lastDay)return;
    const previous=lastDay;lastDay=current;
    // Advance empty defaults after midnight; keep the date attached to an unsaved draft.
    if($('#tx-date').value===previous && !$('#tx-amount').value && !$('#tx-note').value)$('#tx-date').value=current;
    if($('#snapshot-date').value===previous && !['assets','debt','available'].some(k=>$('#snapshot-'+k).value))$('#snapshot-date').value=current;
    ['#tx-date','#analysis-anchor','#snapshot-date'].forEach(id=>$(id).max=current);
  }
  async function refresh({background=false, includeManagement=true, resetPhoneEvents=false} = {}) {
    const newDay=lastDay!==today();
    advanceDay();
    const request=++stateRequest, previousRevision=S?.revision;
    const next=await api('/state');
    if(request!==stateRequest || (background && busy))return S;
    S = next;
    render({background});
    acceptPhoneEvents(next, resetPhoneEvents);
    if(background && (newDay || previousRevision!==S.revision)){if(page==='history')await loadHistory();if(page==='analysis')await loadAnalysis();}
    // The supplementary observation request must not delay entry setup or a saved record.
    if(includeManagement)void management?.reload();
    return S;
  }
  function render({background=false} = {}) {
    const s = S.stats, cfg = S.settings || {};
    appearance(cfg);
    if (cfg.ritual_enabled === false && activeRitual) stopRitual();
    $('#version').textContent = 'v' + S.version;
    $('#first-run').hidden = !!S.settings;
    $('#freedom-days').textContent = integer(s.freedom_days_bought);
    $('#fractional-days').textContent = s.cost_ready ? `连续估算 ${Number(s.freedom_days_exact).toFixed(2)} 天 · 方格只显示完整日` : '等待有效的生活成本估计，再把资源换成时间。';
    $('#cost-label').textContent = s.cost_source;
    $('#net-savings').textContent = money(s.net_savings);
    $('#daily-cost').textContent = s.cost_ready ? money(s.avg_daily_expense) : '尚未建立';
    $('#total-income').textContent = money(s.total_income);
    $('#total-expense').textContent = money(s.total_expense);
    const ratio = s.future_cells > 0 ? s.lit_count / s.future_cells : 0;
    $('#coverage').textContent = `${(ratio * 100).toFixed(1)}% 已覆盖`;
    $('#remaining').textContent = `尚余 ${integer(Math.max(0,s.future_cells-s.lit_count))} 天`;
    $('.progress-track').setAttribute('aria-valuenow', (ratio * 100).toFixed(1));
    $('#asset-bar').style.width = `${s.future_cells ? s.asset_lit / s.future_cells * 100 : 0}%`;
    $('#income-bar').style.width = `${s.future_cells ? s.income_lit / s.future_cells * 100 : 0}%`;
    let modelNote = `${s.cost_source} · 观察跨度 ${integer(s.tracking_days)} 天。`;
    if (s.expense_mode === 'ledger') modelNote += ' 累计生活消耗 ÷ 首笔记录至今天（或覆盖天数）；漏记和补账会改变估计。';
    if (s.use_initial_assets) modelNote += ` 独立资产 ${money(s.initial_assets)}，单独折算 ${integer(s.asset_freedom)} 天，不受负净储蓄直接扣减。`;
    if (s.overflow) modelNote += ` 超出当前人生区间 ${integer(s.overflow)} 天。`;
    if (s.target_reached) modelNote += ' 已到达人生坐标，可在设置中调整目标年龄。';
    $('#model-note').textContent = modelNote;
    $('#excluded-note').hidden = !s.excluded_count;
    $('#excluded-note').textContent = `${s.excluded_count} 笔记录因日期在今天之后或出生日期之前暂不计入自由模型，完整账本和备份仍保留它们。`;
    grid?.setData({...s, registration_days:S.habits.registration_days});
    $('#grid-empty').hidden = Boolean(s.total_cells && grid);
    $('#grid-caption').textContent = `${integer(s.future_cells)} 个剩余人生方格 · 一格一天。${s.future_cells?'发光处是今天。':''}${s.lit_count>1?'另一处描边是最后一盏亮灯。':''}拖动查看，滚轮缩放。${s.fully_covered ? '当前区间已覆盖。' : ''}`;
    $('#asset-legend').hidden = !s.use_initial_assets;
    $('#past-legend').hidden = !s.past_cells;
    $('#tracked-legend').hidden = !grid?.registered?.size;
    if (grid?.colors) {
      for (const key of ['past','tracked','asset','gold','unlit'])
        $('#grid-legend').style.setProperty('--cell-'+key,grid.colors[key]);
    }
    const homeOrder = cfg.home_module_order || Object.keys(moduleNames);
    // Preserve the old four-slot order in settings and portable backups.
    homeOrder.map(id=>id==='habits'?'recent':id).forEach((id,i) => { const module = $(`[data-module="${id}"]`); if (module) module.style.order = i; });
    $('#activity-stats').hidden = $('#activity-heatmap').hidden = $('#activity-caption').hidden = cfg.habit_center === false;
    $('#grid-end').disabled = !s.lit_count;
    $('#entry-tip').hidden = cfg.inline_tips_enabled === false;
    $('#submit-tx').disabled = busy || !S.settings;
    $('#recent-list').innerHTML = transactionList(S.transactions.slice(0,6));
    renderHabits();
    renderFrequent();
    // A phone sync may update the read views while a manual entry is still a draft.
    if(!background || !$('#entry-form').contains(document.activeElement))renderPresets();
    const review = S.habits.weekly_review;
    $('#weekly-review').hidden = cfg.weekly_review_enabled === false || !review.available;
    $('#weekly-review').classList.toggle('unread', review.unread);
    requestAnimationFrame(() => grid?.resize());
  }
  function transactionList(rows) {
    if (!rows.length) return '<p class="empty">还没有记录。真实发生时，再留下一笔。</p>';
    return rows.map(t => `<div class="transaction ${t.type}"><span class="transaction-mark">${t.type==='income'?'↗':'↘'}</span><div class="transaction-info"><strong>${esc(t.note || (t.type==='income'?'新增财富':'生活消耗'))}</strong><small>${esc(t.occurred_on)}${t.system_kind ? ' · 系统基准收入' : t.type==='expense' ? ` · ${esc(S.categories[t.category_id])}${t.detail_tag ? ' / '+esc(t.detail_tag) : ''} · ${esc(S.natures[t.nature])}` : ''}</small></div><span class="transaction-amount">${t.type==='income'?'+':'−'}${money(t.amount)}</span><div class="transaction-actions">${t.system_kind ? '<button data-opening>设置</button>' : `<button data-edit="${t.id}">编辑</button><button data-delete="${t.id}" aria-label="删除 ${esc(t.note || '记录')}">删除</button>`}</div></div>`).join('');
  }
  function habitStats() {
    const h = S.habits;
    return `<div><strong>${integer(h.recorded_days)}</strong><span>实际登记日 · 含导入和补录</span></div><div><strong>${integer(h.current_streak)}</strong><span>连续登记 · 最长 ${h.longest_streak} 天</span></div><div><strong>${h.coverage_days} / ${h.coverage_denominator}</strong><span>近期登记天数 / 自然日</span></div>`;
  }
  function renderHabits() {
    $('#activity-stats').innerHTML = habitStats();
    const sources = {entry:'登记',import:'账单导入',review:'核账补录'};
    const h = S.habits, days = h.registration_days || [];
    const heat = h.grid.map(c => {
      const label = esc(c.date+' · '+(c.future?'未到日期':sources[c.source] || '无登记记录'));
      return `<div class="heat-cell ${c.future?'future':''}" data-level="${c.level}" title="${label}" aria-label="${label}"></div>`;
    }).join('');
    $('#activity-heatmap').innerHTML = heat;
    $('#activity-archive').hidden = S.settings?.habit_center === false || !days.length;
    $('#activity-dates').textContent = Object.entries(sources).map(([key,name])=>{
      const list = days.filter(d=>d.source===key).map(d=>d.date);
      return list.length ? name+'（'+list.length+' 天） '+list.join('、') : '';
    }).filter(Boolean).join('\n');
    $('#activity-caption').textContent = '最近 12 周 · 同日写入只标一格。账本有 '+integer(h.flow_days || 0)+' 个收支发生日，不能据此判断是否当天登记。';
    $('#achievement-card').hidden = S.settings?.achievements_enabled === false;
    $('#achievements').innerHTML = S.habits.achievements.map(a => `<div class="achievement ${a.unlocked?'unlocked':''}"><strong>${a.unlocked?'✦':'◇'} ${esc(a.name)}</strong><span>${a.unlocked?'已解锁':`${a.current} / ${a.target}`}</span></div>`).join('');
    $('#missed-prompt').hidden = !S.habits.missed_prompt || S.settings?.missed_prompt_enabled === false;
    $('#missed-prompt').innerHTML = esc(S.habits.missed_prompt || '') + '<button id="backfill-yesterday">补一笔真实记录</button>';
  }
  function renderFrequent() {
    $('#frequent-presets').hidden = S.settings?.quick_entry_enabled === false || !S.habits.frequent_presets.length;
    $('#frequent-presets').innerHTML = '<span class="caption">最近常用</span>' + S.habits.frequent_presets.map(p => `<button type="button" data-use-preset="${p.id}">${esc(p.label)} <span>${esc(S.categories[p.category_id])}</span></button>`).join('');
  }
  function renderPresets() {
    const selected = $('#tx-preset').value;
    const category = $('#tx-category').value;
    $('#tx-preset').innerHTML = '<option value="">不使用标签</option>' + S.presets.filter(p => p.category_id === category).map(p => `<option value="${p.id}">${esc(p.label)}</option>`).join('');
    if ([...$('#tx-preset').options].some(o => o.value===selected)) $('#tx-preset').value = selected;
    $('#preset-list').innerHTML = S.presets.length ? S.presets.map(p => `<div class="transaction"><div class="transaction-info"><strong>${esc(p.label)}</strong><small>${esc(S.categories[p.category_id])} · ${esc(S.natures[p.nature])}${p.note ? ' · '+esc(p.note) : ''}</small></div><button data-remove-preset="${p.id}">移除</button></div>`).join('') : '<p class="empty">还没有快捷标签。为常见场景取个名字。</p>';
  }
  function applyPreset(id) {
    const p = S.presets.find(x => x.id===Number(id)); if (!p) return;
    setType('expense'); $('#tx-category').value = p.category_id; renderPresets(); $('#tx-preset').value = String(p.id); $('#tx-nature').value = p.nature;
    if (!$('#tx-note').value) $('#tx-note').value = p.note;
    $('#tx-amount').focus();
  }
  function setType(type) {
    txType = type; $$('[data-type]').forEach(b => {b.classList.toggle('selected',b.dataset.type===type);b.setAttribute('aria-pressed',String(b.dataset.type===type));});
    $('#expense-fields').hidden = type==='income'; $('#submit-tx').textContent = type==='income'?'记录新增财富':'记录生活消耗';
  }
  function fillSelects() {
    ['#tx-category','#edit-category','#preset-category'].forEach(id => options($(id),S.categories));
    ['#tx-nature','#edit-nature','#preset-nature'].forEach(id => { options($(id),S.natures); $(id).value='unset'; });
    ['#history-category','#trend-category'].forEach(id => options($(id),S.categories,'全部分类'));
    $('#tx-category').value='uncategorized';
  }
  async function navigate(next) {
    if (!S) return;
    closeDialogs(); clearError();
    if(expanded)expandView(false);
    const changed = next !== page;
    if (changed) {
      stopRitual();
      catchUpSilently = true;
    }
    page = next; $$('.page').forEach(p => p.hidden = p.id!=='page-'+next);
    if (next==='home') {
      grid?.resume();
      grid?.resize();
      if (changed) void backgroundRefresh();
    } else grid?.pause();
    $$('nav [data-page]').forEach(b => b.classList.toggle('active',b.dataset.page===next));
    const headings={home:['把钱翻译成时间','你的自由，正在发生。'],management:['消费 · 财富 · 生活经营','收支、净资产与生活成本'],analysis:['看清每一次选择','自由，花在了哪里。'],history:['真实记录，随时修正','让每一笔，都有来处。'],activity:['不必打卡，也能留下痕迹','记录，是为了更自由。'],presets:['让记录更顺手','为日常场景取个名字。'],guide:['指南 / 理念','为了选择，而记录。']};
    $('#page-eyebrow').textContent=headings[next][0]; $('#page-title').textContent=headings[next][1];
    history.replaceState(null,'','#'+next);
    if (next==='analysis') await loadAnalysis();
    if (next==='history') { historyOffset=0; await loadHistory(); }
    if (next==='management') await management.reload();
    if (page===next) window.scrollTo({top:0,behavior:'instant'});
  }
  async function loadHistory() {
    const key=++historyRequest;
    const args=new URLSearchParams({limit:'100',offset:String(historyOffset),q:$('#history-query').value,type:$('#history-type').value,category_id:$('#history-category').value});
    const data=await api('/transactions?'+args); if(key!==historyRequest)return;
    historyRows=data.transactions;historyTotal=data.total;
    $('#history-list').innerHTML=transactionList(historyRows);$('#history-count').textContent=`共 ${integer(data.total)} 笔匹配记录，每页最多显示 100 笔。`;
    $('#history-page').textContent=`${Math.floor(historyOffset/100)+1} / ${Math.max(1,Math.ceil(data.total/100))}`;
    $('#history-prev').disabled=historyOffset===0;$('#history-next').disabled=historyOffset+100>=data.total;
  }
  async function loadAnalysis() {
    const request=++analysisRequest;
    const args=new URLSearchParams({period:$('#analysis-period').value,anchor:$('#analysis-anchor').value,category_id:$('#trend-category').value,detail_tag:$('#trend-tag').value});
    const data=await api('/analysis?'+args);if(request!==analysisRequest)return;
    if(args.get('detail_tag') && !data.tags.includes(args.get('detail_tag'))){
      $('#trend-tag').value='';return loadAnalysis();
    }
    $('#analysis-range').textContent=`本期 ${data.start} 至 ${data.end} · 对比 ${data.previous_start} 至 ${data.previous_end} · ${data.record_count} 笔生活消耗`;
    $('#analysis-metrics').innerHTML=`<div><span>本期生活消耗</span><strong>${money(data.total)}</strong></div><div><span>上期同期</span><strong>${money(data.previous_total)}</strong></div><div><span>金额变化</span><strong>${data.delta>0?'+':''}${money(data.delta)}</strong><small>${data.delta_pct===null?'上期为 0，不计算增长率':`${data.delta_pct>0?'+':''}${data.delta_pct}%`}</small></div>`;
    const bars=rows => rows.length ? rows.map(r=>`<div class="bar-row"><div class="split"><span>${esc(r.name)}</span><span>${money(r.amount)} · ${r.share}%</span></div><div class="track"><div class="fill" style="width:${r.share}%"></div></div></div>`).join('') : '<p class="empty">这个周期还没有生活消耗。</p>';
    $('#category-bars').innerHTML=bars(data.categories);$('#nature-bars').innerHTML=bars(data.natures);
    const currentTag=$('#trend-tag').value;$('#trend-tag').innerHTML='<option value="">全部标签</option>'+data.tags.map(t=>`<option value="${esc(t)}">${esc(t)}</option>`).join('');if(data.tags.includes(currentTag))$('#trend-tag').value=currentTag;
    renderReview(data);
    renderTrend(data.trend);
    $('#export-csv').href='/api/analysis.csv?'+new URLSearchParams({period:data.period,anchor:$('#analysis-anchor').value});
  }
  function renderReview(data) {
    const panel=$('#review-panel'), r=data.review;
    panel.hidden=!r;
    if(!r)return;
    const {week:w,simulation:sim}=r, a=w.action;
    const date=d=>d.slice(5);
    const line=(label,text)=>'<p><b>'+esc(label)+'</b> '+esc(text)+'</p>';
    const time=hours=>hours>=24?(hours/24).toFixed(2)+' 天':hours>=1?hours.toFixed(1)+' 小时':Math.round(hours*60)+' 分钟';
    const shift=v=>v===0?'持平':(v>0?'多':'少')+money(Math.abs(v));
    let why='';
    if(r.peak){
      const peak=r.peak, top=r.largest;
      why+=line('支出集中在哪',date(peak.date)+' 记了 '+money(peak.amount)+'，占本期 '+(100*peak.amount/data.total).toFixed(1)+'%。最大单笔在 '+date(top.date)+'，'+top.category+' '+money(top.amount)+'。');
    } else why+=line('暂无支出记录','先核对这个周期的流水，空白不代表零消费。');
    if(data.previous_total && r.drivers.length){
      const moves=r.drivers.map(d=>d.name+shift(d.delta)).join('，');
      const d=r.drivers[0], rest=Math.round((data.delta-d.delta)*100)/100;
      why+=line('变化来自哪里',moves+'。除'+d.name+'外，其余支出合计'+shift(rest)+'。');
    } else if(!data.previous_total)why+=line('对比基线','上期没有支出记录，无法判断消费习惯是否变化。');
    if (data.previous_total && r.previous_largest && r.previous_largest.amount >= data.previous_total*.3){
      const prev = r.previous_largest;
      why+=line('看清基数','上期仅 '+date(prev.date)+' 一笔'+prev.category+'就有 '+money(prev.amount)+'。先确认它是否会重复，再判断日常开销的变化。');
    }
    if(r.annual){
      why+=line('年度支出','本期已付 '+money(r.annual)+'，其余支出 '+money(data.total-r.annual)+'。为下次同额年付每月预留约 '+money(r.annual/12)+'，预留不再计入消费。');
    }
    if(sim){
      const cost=r.mode==='manual'?'手动日均成本保持 '+money(r.daily):'日均成本会从 '+money(r.daily)+' 降至 '+money(sim.daily);
      why+=line('换成自由时间','保持收入、资产和观察天数不变，假设少花本期计入模型的 '+money(sim.amount)+'，'+cost+'，可覆盖时间增加约 '+time(sim.hours)+'，亮灯增加 '+sim.lights+' 格。');
    } else if(data.total)why+=line('换成自由时间','缺少可比较的有效成本，暂不换算时间。');
    if(r.unknown || r.unset)why+=line('判断边界','未分类 '+money(r.unknown)+'，未判断必要性的支出 '+money(r.unset)+'。两者可能重叠，不能直接算作可省金额。');
    const lastEntry=S.stats.last_record;
    const gap=lastEntry && lastEntry<w.today?'账本最新记录在 '+lastEntry+'，之后的空白不能当作零消费。':'';
    let plan=line('本周进度','截至 '+date(w.today)+' 已记 '+money(w.this)+'，上周同期 '+money(w.previous_same)+'。上周全周 '+money(w.last)+'，其中 '+w.last_days+' 天有支出记录。'+gap);
    if(w.unknown)plan+=line('先核对',date(w.unknown.date)+' 的 '+money(w.unknown.amount)+' 仍未分类。确认用途和个人承担部分，再判断是否要调整。');
    if(a){
      const lead='上周'+a.category+'共 '+a.count+' 笔 '+money(a.last_amount)+'，本周已记 '+money(a.this_amount)+'。';
      const compare={
        transport:'出发前比较两种路线，安全和到达时间优先',
        snack_drink:'购买前先看已有存量，再按同等份量比单价',
        entertainment:'下次有聚会，先把券后总价和人数算清，约好各自承担的金额。个人娱乐则先看单次价',
        household:'下单前先核对家里余量，比较同规格、含运费的到手价',
        study_work:'续费前看过去一周实际用过几次，再对照低一档方案是否满足需要',
        meal:'外卖下单前比较同等份量的到店价和含配送费总价',
        housing_comms:'付款前按实际用量核对套餐和附加费，保留必要保障'
      };
      const example=date(a.date)+' 的 '+(a.tag ? a.tag+' ' : '')+money(a.amount);
      let doIt;
      if(a.nature==='avoidable' && a.tag?.includes('小费'))doIt='你已把 '+example+' 标为可省。下次到店先确认收费项目，结账时只付约定金额。有人临时劝加钱，就说“今天按账单结，谢谢”。';
      else if(a.nature==='avoidable')doIt='下次遇到类似 '+example+' 的可省支出，先等一天，仍然不需要就跳过一次。';
      else {
        const how=compare[a.key]||'付款前比较两种满足同一需求的方案';
        doIt=how+'。以 '+example+' 为例，试找便宜两成、价格在 '+money(a.target)+' 以内的替代。没有合适的就保留原选择。';
      }
      plan+=line('下周试一次',lead+doIt);
      const gain=a.simulation?'按今天账本重算，少花 '+money(a.saving)+' 约能多覆盖 '+time(a.simulation.hours)+(a.simulation.lights===0?'，还没跨过一整格。':'，多亮 '+a.simulation.lights+' 格。'):'试算差额 '+money(a.saving)+'。';
      plan+=line('周日复盘',gain+(a.nature==='avoidable'?'只核对实际遇到的场景。没有遇到，就不算省了一笔。':'记下实际差价和多花的时间，确认体验是否值得再继续。'));
    } else {
      plan+=line('下周先做一件事',w.last_days?'下周先保留必要开销，周日核对金额最大的一笔是否属于分摊或年付，再决定是否需要调整。':'用官方账单核对上周流水，周日再看实际支出。没有发生消费就不补假账。');
    }
    panel.innerHTML='<section><h2>本期 · 钱换走了多少时间</h2>'+why+'</section><section><h2>下周行动 <small>'+esc(w.start+' 至 '+w.end)+'</small></h2>'+plan+'</section>';
  }

  function renderTrend(rows) {
    const max=Math.max(.01,...rows.map(r=>r.amount));
    const width=Math.max(76,...rows.map(r=>14+money(r.amount).length*10));
    const chart=$('#trend-chart'), detail=$('#trend-detail');
    detail.hidden=true;detail.innerHTML='';
    $('#trend-note').textContent='柱图按所选分类和标签筛选，合计 '+money(rows.reduce((n,r)=>n+Math.round(r.amount*100),0)/100)+'。点击柱子查看明细，顶部复盘使用全周期数据。';
    chart.innerHTML='<div class="trend-columns" style="--bar-width:'+width+'px">'+rows.map((r,i)=>
      '<button class="trend-column" aria-expanded="false" aria-controls="trend-detail" data-bar="'+i+'" aria-label="'+esc(r.key+' '+money(r.amount))+'">'+
      '<strong>'+money(r.amount)+'</strong><i style="height:'+(r.amount?Math.max(2,r.amount/max*154):0)+'px"></i><span>'+esc(r.key.slice(5)+(r.key.length===7?'月':''))+'</span></button>'
    ).join('')+'</div>';
    chart.onclick=e=>{
      const bar=e.target.closest('[data-bar]');if(!bar)return;
      const open=bar.getAttribute('aria-expanded')!=='true';
      chart.querySelectorAll('[data-bar]').forEach(el=>el.setAttribute('aria-expanded',String(open && el===bar)));
      detail.hidden=!open;
      if(!open)return;
      const r=rows[Number(bar.dataset.bar)], list=r.entries||[];
      detail.innerHTML='<h3>'+esc(r.key)+' · '+money(r.amount)+' · '+list.length+' 笔</h3>'+
        (list.length ? list.map(t=>'<div><span>'+esc(t.date.slice(5)+' · '+t.name+' · '+(t.note||'无备注'))+'</span><strong>'+money(t.amount)+'</strong></div>').join(''):'该范围没有匹配的支出记录。');
    };
    $('#trend-table').innerHTML='<table><thead><tr><th>日期</th><th>生活消耗</th></tr></thead><tbody>'+rows.map(r=>`<tr><td>${esc(r.key)}</td><td>${money(r.amount)}</td></tr>`).join('')+'</tbody></table>';
  }
  async function weeklyReview() {
    $('#analysis-period').value='week';$('#analysis-anchor').value=S.habits.weekly_review.anchor;$('#trend-category').value='';$('#trend-tag').value='';
    await navigate('analysis'); await api('/review/seen','POST',{}); await refresh();
  }
  function equivalentTime(result) {
    const hours = result.equivalent_hours;
    if (!Number.isFinite(hours) || hours < 0) return '自由时间暂无法折算';
    if (hours === 0) return '自由时间变化 0 秒';
    const seconds = Math.floor(hours * 3600 + 1e-7);
    const days = Math.floor(seconds / 86400);
    const wholeHours = Math.floor(seconds / 3600) % 24;
    const minutes = Math.floor(seconds / 60) % 60;
    const amount = [
      days && `${integer(days)} 天`,
      wholeHours && `${wholeHours} 小时`,
      minutes && `${minutes} 分钟`,
      seconds < 60 && (seconds ? `${seconds} 秒` : '不到 1 秒'),
    ].filter(Boolean).join(' ');
    return (result.animation === 'light_up' ? '买回 ' : '花掉 ') + amount + '自由时间';
  }

  function showReceipt(receipt, status = '') {
    const result = receipt.result;
    const deltaHint = !result.recalibrated && S.settings?.freedom_delta_hint !== false && Number.isFinite(result.exact_delta) && Math.abs(result.exact_delta) >= 0.005
      ? `连续估算 ${result.exact_delta >= 0 ? '+' : ''}${result.exact_delta.toFixed(2)} 天。 ` : '';
    const title = receipt.phone ? `手机到账 · ${result.title}` : result.title;
    const milestone = result.celebrate ? ' 当前人生区间已覆盖。' : '';
    toast(title, `${equivalentTime(result)}。 ${deltaHint}${result.detail || ''}${milestone}${status}`.trim());
  }

  function stopRitual(clearQueue = true) {
    if (clearQueue) phoneQueue.length = 0;
    if (!activeRitual) return;
    activeRitual = null;
    $('#ritual-overlay').hidden = true;
    ritualGrid?.pause();
    ritualGrid?.cancel();
  }

  function visibleHome() {
    return page === 'home' && !document.hidden && !$('dialog[open]');
  }

  function finishRitual(receipt, error) {
    if (activeRitual !== receipt) return;
    stopRitual(false);
    if (error) {
      showReceipt(receipt, ' 灯阵动画未完成，账本已刷新。');
    } else if (receipt.result.celebrate && !phoneQueue.length && visibleHome() && !busy && !$('#tx-amount').value && !$('#tx-note').value) {
      try { audio.celebrateChord(); } catch (_) {}
      dialogOpen('#celebration');
    }
    playQueuedPhone();
  }

  function playRitual(receipt) {
    if (!visibleHome()) return false;
    const {result, before} = receipt;
    showReceipt(receipt);
    if (S.settings?.ritual_enabled === false || motion.matches || stageUnavailable) return false;
    const ignite = result.animation === 'light_up';
    const after = result.stats || S.stats;
    const from = result.lit_before, to = result.lit_after;
    const range = !result.recalibrated && Number.isInteger(from) && Number.isInteger(to) &&
      Math.min(from,to) >= 0 && Math.max(from,to) <= after.future_cells && (ignite ? to > from : from > to);

    stopRitual(false);
    activeRitual = receipt;
    receipt.focusOrigin = document.activeElement;
    const overlay = $('#ritual-overlay');
    try {
      if (!ritualGrid) {
        ritualGrid = new window.LifeGrid($('#ritual-grid'), audio);
        ritualGrid.onDrawError = error => {
          stageUnavailable = true;
          if (activeRitual) finishRitual(activeRitual,error);
        };
      }
      overlay.dataset.direction = result.animation;
      $('#ritual-title').textContent = receipt.phone ? `手机到账 · ${result.title}` : result.title;
      $('#ritual-time').textContent = equivalentTime(result);
      $('#ritual-count').textContent = Number.isInteger(from) && Number.isInteger(to) && from !== to
        ? `完整灯格 ${integer(from)} → ${integer(to)}` : `完整灯格 ${integer(to ?? after.lit_count)}`;
      $('#ritual-detail').textContent = result.recalibrated ? '生活成本或日期基准同时更新'
        : range ? '一格代表一天' : '本次灯光特写 · 一格仍代表完整一天';
      overlay.hidden = false;
      ritualGrid.setTheme('midnight');
      const stage = {...after, registration_days:S.habits.registration_days};
      ritualGrid.setData(range ? {
        ...stage,
        lit_count:from,
        asset_lit:Math.min(from,before?.asset_lit ?? after.asset_lit ?? 0),
        income_lit:Math.max(0,from-(before?.asset_lit ?? after.asset_lit ?? 0)),
      } : stage);
      ritualGrid.resize();
      ritualGrid.resume();
      const done = range
        ? (ignite ? ritualGrid.lightUp(from,to) : ritualGrid.extinguish(to,from))
        : ritualGrid.animateCloseup(ignite);
      void done.then(() => finishRitual(receipt), error => finishRitual(receipt,error));
      return true;
    } catch (error) {
      if (!ritualGrid) stageUnavailable = true;
      finishRitual(receipt,error);
      return false;
    }
  }

  function playQueuedPhone() {
    while (!activeRitual && phoneQueue.length) {
      if (!visibleHome()) { phoneQueue.length = 0; return; }
      playRitual(phoneQueue.shift());
    }
  }

  function acceptPhoneEvents(next, reset) {
    const events = next.phone_events || (next.latest_phone_event ? [next.latest_phone_event] : []);
    const show = phoneBaseline && !reset && !catchUpSilently && visibleHome();
    for (const result of events) {
      if (!result.id || seenPhoneEvents.has(result.id)) continue;
      seenPhoneEvents.add(result.id);
      if (show && (result.animation === 'light_up' || result.animation === 'extinguish')) {
        phoneQueue.push({result, phone:true});
      }
    }
    phoneBaseline = true;
    if (visibleHome()) catchUpSilently = false;
    playQueuedPhone();
  }

  function applySavedTransaction(result) {
    // Ignore an in-flight read that could have captured the ledger before this commit.
    stateRequest++;
    const transaction = result.transaction;
    const known = S.transactions.some(row => row.id === transaction.id);
    const transactions = [transaction, ...S.transactions.filter(row => row.id !== transaction.id)];
    transactions.sort((a,b) => b.occurred_on.localeCompare(a.occurred_on) || b.id-a.id);
    S = { ...S, stats:result.stats, transactions:transactions.slice(0,50),
      transaction_count:S.transaction_count + (known || result.replayed ? 0 : 1) };
    render({background:true});
  }
  async function submitTransaction(event) {
    event.preventDefault();if(busy || !S.settings)return;
    const preset=S.presets.find(p=>p.id===Number($('#tx-preset').value));
    const body={type:txType,amount:$('#tx-amount').value,occurred_on:$('#tx-date').value,note:$('#tx-note').value.trim(),category_id:$('#tx-category').value,nature:$('#tx-nature').value,detail_tag:preset?.label || ''};
    const signature=JSON.stringify(body);
    if(pendingEntry?.signature!==signature)pendingEntry={signature,key:crypto.randomUUID()};body.entry_key=pendingEntry.key;
    busy=true;$('#submit-tx').disabled=true;const before=S.stats;let committed=false;
    try {
      try { if(S.settings.sound_enabled && S.settings.ritual_enabled!==false && !motion.matches)audio.ensure(); } catch (_) {}
      const result=await api('/transactions','POST',body);committed=true;pendingEntry=null;
      $('#tx-amount').value='';$('#tx-note').value='';
      applySavedTransaction(result);
      if (result.replayed) toast('这笔记录已经保存', '账本已同步。');
      else if (result.animation === 'light_up' || result.animation === 'extinguish') {
        if (visibleHome()) playRitual({result,before});
        else showReceipt({result,before});
      } else toast(result.title,result.detail);
    } catch(error) { if(committed)throw new Error('记录已经保存，但刷新失败。请刷新页面查看，不必重复输入。');throw error; }
    finally {
      busy=false;
      $('#submit-tx').disabled=!S.settings;
      if (committed || backgroundPending) void backgroundRefresh();
    }
  }
  function openSettings() {
    if(!S)return;
    const s=S.settings || {mode:'quick',expense_mode:'manual',manual_daily_expense:100,target_age:80,font_scale:100,home_module_order:Object.keys(moduleNames),...onboardingAppearance};
    $('#cfg-birth').value=s.birth_date || '';$('#cfg-birth').max=today();$('#cfg-age').value=s.target_age;
    $('#cfg-mode').value=s.mode;$('#cfg-cost-mode').value=s.expense_mode;$('#cfg-cost').value=s.manual_daily_expense || 100;$('#cfg-opening').value=S.opening_balance;
    $('#cfg-days').value=s.tracking_days_override || 0;$('#cfg-past').checked=!!s.show_past;$('#cfg-assets-enabled').checked=!!s.use_initial_assets;$('#cfg-assets').value=s.initial_assets || 0;
    $('#cfg-theme').value=s.theme || 'midnight';$('#cfg-font').value=s.font_family || 'system';$('#cfg-scale').value=s.font_scale || 100;
    $('#feedback-switches').innerHTML=Object.entries(switchNames).map(([id,label])=>`<label class="check"><input id="cfg-${id}" type="checkbox" ${s[id]===false || (id==='sound_enabled'&&!s[id])?'':'checked'}>${label}</label>`).join('');
    dormant={...(s.advanced_dormant || {})};order=[...(s.home_module_order || Object.keys(moduleNames))];renderOrder();settingsVisibility();closeDialogs();dialogOpen('#settings-dialog');
  }
  function renderOrder() {
    $('#module-order').innerHTML=order.map((id,i)=>`<li><span>${moduleNames[id]}</span><button type="button" data-move="${i}" data-dir="-1" aria-label="上移${moduleNames[id]}" ${i===0?'disabled':''}>↑</button><button type="button" data-move="${i}" data-dir="1" aria-label="下移${moduleNames[id]}" ${i===order.length-1?'disabled':''}>↓</button></li>`).join('');
  }
  function settingsVisibility() {
    const advanced=$('#cfg-mode').value==='advanced',ledger=advanced && $('#cfg-cost-mode').value==='ledger';
    $('#advanced-cost').hidden=!advanced;$('#advanced-fields').hidden=!advanced;$('#manual-cost-field').hidden=ledger;$('#tracking-field').hidden=!ledger;$('#cfg-cost').required=!ledger;
  }
  function advancedValues(){return {expense_mode:$('#cfg-cost-mode').value,manual_daily_expense:$('#cfg-cost').value,show_past:$('#cfg-past').checked,use_initial_assets:$('#cfg-assets-enabled').checked,initial_assets:$('#cfg-assets').value,tracking_days_override:Number($('#cfg-days').value)};}
  function switchMode(){
    if($('#cfg-mode').value==='quick'){dormant=advancedValues();if(!Number($('#cfg-cost').value))$('#cfg-cost').value='100';}
    else if(Object.keys(dormant).length){$('#cfg-cost-mode').value=dormant.expense_mode || 'manual';$('#cfg-cost').value=dormant.manual_daily_expense || 100;$('#cfg-days').value=dormant.tracking_days_override || 0;$('#cfg-past').checked=!!dormant.show_past;$('#cfg-assets-enabled').checked=!!dormant.use_initial_assets;$('#cfg-assets').value=dormant.initial_assets || 0;}
    settingsVisibility();
  }
  async function saveSettings(event){
    event.preventDefault();if(busy)return;busy=true;const submit=$('#settings-form button[type="submit"]');submit.disabled=true;
    const body={...advancedValues(),birth_date:$('#cfg-birth').value,target_age:Number($('#cfg-age').value),mode:$('#cfg-mode').value,opening_balance:$('#cfg-opening').value,theme:$('#cfg-theme').value,font_family:$('#cfg-font').value,font_scale:Number($('#cfg-scale').value),home_module_order:order,advanced_dormant:dormant};
    Object.keys(switchNames).forEach(k=>body[k]=$('#cfg-'+k).checked);
    try{await api('/settings','POST',body);$('#settings-dialog').close();await refresh();toast('设置已保存','生活成本与人生坐标已重新计算。');}
    finally{busy=false;submit.disabled=false;$('#submit-tx').disabled=!S.settings;}
  }
  function startOnboarding(){onboardingStep=0;closeDialogs();renderOnboarding();dialogOpen('#onboarding-dialog');}
  function renderOnboarding(){
    const slides=[
      '<p class="eyebrow">01 / 03 · 一盏属于你的灯</p><h2>把钱，翻译成时间。</h2><p>不止知道赚了多少、花了多少。试着看见：现有的自由资源，为自己买回了多少可以自主选择的日子。</p><label>阅读主题<select id="onboard-theme"><option value="midnight">深夜金</option><option value="paper">纸上自由</option></select></label><label>阅读字号<select id="onboard-scale"><option value="90">90%</option><option value="100" selected>100%</option><option value="110">110%</option></select></label>',
      '<p class="eyebrow">02 / 03 · 真实比漂亮重要</p><h2>记下现实，不给消费打分。</h2><p>新增财富买回未来时间。生活消耗把未来自由交换成今天的价值。值不值，由你决定。</p><p>账户互转、借款本金、已记过的消费还款不重复计入。退款和报销可以修正原支出。</p><p>一格代表一天，未跨整数边界时也会告诉你小数变化。动画只表达数据，随时可以跳过。</p>',
      '<p class="eyebrow">03 / 03 · 从今天的估计开始</p><h2>先给自由一个坐标。</h2><p>填写出生日期、目标年龄、日均生活成本与起始自由本金，就能看到第一张人生方格。</p><p>目标年龄不是寿命预测，生活成本可以持续校准。全部点亮表示当前假设下的区间被覆盖，不是永久退休证明。</p><p>账本保存在此电脑。启用安卓采集后，手机暂存并通过已配对局域网加密同步，无云端账号。使用一段时间后，记得从设置导出完整 JSON 备份。</p>'
    ];
    $('#onboarding-content').innerHTML=slides[onboardingStep];$('#onboarding-prev').hidden=onboardingStep===0;$('#onboarding-next').textContent=onboardingStep===2?(S.settings?'回到我的指南灯':'建立我的指南灯'):'继续';
    if(onboardingStep===0){$('#onboard-theme').value=S.settings?.theme || onboardingAppearance.theme || 'midnight';$('#onboard-scale').value=String(S.settings?.font_scale || onboardingAppearance.font_scale || 100);}
  }
  async function previewRestore(event){
    const file=event.target.files[0];event.target.value='';if(!file)return;
    if(file.size>64*1024*1024)throw new Error('备份超过 64 MB，请使用数据库备份方式迁移。');
    try{restoreDocument=JSON.parse((await file.text()).replace(/^\uFEFF/,''));}catch(_){throw new Error('文件不是有效 JSON，原账本没有改变。');}
    restorePreview=await api('/backup/preview','POST',restoreDocument);
    $('#restore-preview').innerHTML=`<p>来源：${esc(restorePreview.source)}</p><div class="summary-metrics"><div><span>待恢复记录</span><strong>${integer(restorePreview.transaction_count)}</strong></div><div><span>当前记录</span><strong>${integer(restorePreview.current_count)}</strong></div><div><span>快捷标签</span><strong>${restorePreview.preset_count}</strong></div><div><span>资产快照</span><strong>${integer(restorePreview.snapshot_count)}</strong></div></div><p class="note">恢复会一并替换资产快照，并重置本机运行观测日志；连续观察需要重新积累。按当前日期重新计算：${integer(restorePreview.stats.freedom_days_bought)} 个完整自由日。${restorePreview.stats.excluded_count ? `其中 ${restorePreview.stats.excluded_count} 笔日期在当前模型区间之外，保留但暂不计入。` : ''}</p>`;
    closeDialogs();dialogOpen('#restore-dialog');
  }
  async function confirmRestore(){
    if(busy || !restorePreview)return;busy=true;$('#confirm-restore').disabled=true;
    try{const result=await api('/backup/restore','POST',{document:restoreDocument,...restorePreview,confirm:true});stopRitual();closeDialogs();restoreDocument=null;restorePreview=null;await refresh({resetPhoneEvents:true});fillSelects();render();await navigate('home');toast('账本已恢复','恢复前的数据库副本保存在：'+result.recovery_backup);}
    finally{busy=false;$('#confirm-restore').disabled=false;$('#submit-tx').disabled=!S.settings;}
  }
  function openEdit(id){
    const t=[...S.transactions,...historyRows].find(x=>x.id===id);if(!t)return;
    editId=id;$('#edit-type').value=t.type;$('#edit-date').value=t.occurred_on;$('#edit-date').max=today();$('#edit-date').min=S.settings?.birth_date || '';
    $('#edit-amount').value=t.amount;$('#edit-category').value=t.category_id;$('#edit-nature').value=t.nature;$('#edit-tag').value=t.detail_tag;$('#edit-note').value=t.note;
    dialogOpen('#edit-dialog');
  }
  async function saveEdit(event){
    event.preventDefault();if(busy)return;busy=true;const b=$('#edit-form button[type="submit"]');b.disabled=true;
    try{await api('/transactions/'+editId,'PUT',{type:$('#edit-type').value,occurred_on:$('#edit-date').value,amount:$('#edit-amount').value,category_id:$('#edit-category').value,nature:$('#edit-nature').value,detail_tag:$('#edit-tag').value,note:$('#edit-note').value});$('#edit-dialog').close();await refresh();if(page==='history')await loadHistory();toast('记录已修正','统计、分类分析和自由天数已重新计算。');}
    finally{busy=false;b.disabled=false;$('#submit-tx').disabled=!S.settings;}
  }
  async function deleteTransaction(id){
    if(busy || !confirm('删除这笔真实记录？删除后会重新计算账本。'))return;busy=true;
    try{await api('/transactions/'+id,'DELETE');await refresh();if(page==='history'){if(historyRows.length===1&&historyOffset>0)historyOffset-=100;await loadHistory();}toast('记录已删除','账本已经重新计算。');}
    finally{busy=false;$('#submit-tx').disabled=!S.settings;}
  }

  document.addEventListener('click',safe(async e=>{
    const b=e.target.closest('button,a');if(!b)return;
    if(b.dataset.close!==undefined){b.closest('dialog').close();return;}
    if(b.dataset.page){e.preventDefault();await navigate(b.dataset.page);}
    if(b.dataset.restore!==undefined)$('#restore-file').click();
    if(b.dataset.type)setType(b.dataset.type);
    if(b.dataset.edit)openEdit(Number(b.dataset.edit));
    if(b.dataset.delete)await deleteTransaction(Number(b.dataset.delete));
    if(b.dataset.opening!==undefined)openSettings();
    if(b.dataset.usePreset)applyPreset(b.dataset.usePreset);
    if(b.dataset.removePreset){await api('/presets/'+b.dataset.removePreset,'DELETE');await refresh();}
    if(b.dataset.move!==undefined){const i=Number(b.dataset.move),j=i+Number(b.dataset.dir);if(j>=0&&j<order.length){[order[i],order[j]]=[order[j],order[i]];renderOrder();}}
    if(b.id==='backfill-yesterday'){$('#tx-date').value=yesterday();$('[data-module="entry"]').scrollIntoView({block:'center',behavior:'smooth'});$('#tx-amount').focus();}
  }));
  $('#entry-form').addEventListener('submit',safe(submitTransaction));
  $('#settings-form').addEventListener('submit',safe(saveSettings));
  $('#edit-form').addEventListener('submit',safe(saveEdit));
  $('#open-settings').addEventListener('click',openSettings);$('#setup-now').addEventListener('click',openSettings);
  $('#cfg-mode').addEventListener('change',switchMode);$('#cfg-cost-mode').addEventListener('change',settingsVisibility);
  $('#tx-category').addEventListener('change',()=>{$('#tx-preset').value='';renderPresets();});$('#tx-preset').addEventListener('change',e=>applyPreset(e.target.value));
  $('#weekly-review').addEventListener('click',safe(weeklyReview));
  $('#refresh-analysis').addEventListener('click',safe(loadAnalysis));$('#analysis-period').addEventListener('change',safe(loadAnalysis));$('#trend-category').addEventListener('change',safe(async()=>{$('#trend-tag').value='';await loadAnalysis();}));$('#trend-tag').addEventListener('change',safe(loadAnalysis));
  $('#search-history').addEventListener('click',safe(async()=>{historyOffset=0;await loadHistory();}));$('#history-query').addEventListener('keydown',safe(async e=>{if(e.key==='Enter'){historyOffset=0;await loadHistory();}}));
  $('#history-prev').addEventListener('click',safe(async()=>{historyOffset=Math.max(0,historyOffset-100);await loadHistory();}));$('#history-next').addEventListener('click',safe(async()=>{historyOffset+=100;await loadHistory();}));
  $('#preset-form').addEventListener('submit',safe(async e=>{e.preventDefault();const b=$('#preset-form button[type="submit"]');b.disabled=true;try{await api('/presets','POST',{category_id:$('#preset-category').value,label:$('#preset-label').value,note:$('#preset-note').value,nature:$('#preset-nature').value});$('#preset-label').value='';$('#preset-note').value='';await refresh();toast('快捷标签已保存');}finally{b.disabled=false;}}));
  $('#restore-file').addEventListener('change',safe(previewRestore));$('#confirm-restore').addEventListener('click',safe(confirmRestore));
  $('#replay-guide').addEventListener('click',startOnboarding);$('#onboarding-prev').addEventListener('click',()=>{onboardingStep--;renderOnboarding();});
  $('#onboarding-next').addEventListener('click',()=>{if(onboardingStep===0&&!S.settings){onboardingAppearance={theme:$('#onboard-theme').value,font_scale:Number($('#onboard-scale').value)};appearance(onboardingAppearance);}if(onboardingStep<2){onboardingStep++;renderOnboarding();}else{$('#onboarding-dialog').close();if(!S.settings)openSettings();}});
  $('#skip-ritual').addEventListener('click',()=>{
    const origin = activeRitual?.focusOrigin;
    stopRitual(false);
    playQueuedPhone();
    if (!activeRitual && origin?.isConnected) origin.focus({preventScroll:true});
  });
  let expanded = false, drag = null;
  const canvas = $('#grid');
  function expandView(value) {
    expanded = value;
    document.body.classList.toggle('grid-expanded',value);
    $('#expand-grid').textContent = value ? '收起 ×' : '放大查看 ↗';
    $('#expand-grid').setAttribute('aria-expanded',String(value));
    $$('.topbar, #page-home > :not(#home-layout), #home-layout > :not(.life)').forEach(el=>el.inert=value);
    grid?.resize();
    if (grid) {
      const view = grid.viewport;
      if (view.mode==='manual') view.expanded=value;
      else grid.showView(view.mode,value);
    }
  }
  $('#expand-grid').addEventListener('click',()=>expandView(!expanded));
  document.addEventListener('keydown',e=>{if(e.key==='Escape'){stopRitual();if(expanded)expandView(false);}});
  const zoom = dir => grid?.zoomAt(grid.cssW/2,grid.cssH/2,dir);
  $('#grid-plus').addEventListener('click',()=>zoom(1));
  $('#grid-minus').addEventListener('click',()=>zoom(-1));
  $('#grid-focus').addEventListener('click',()=>grid?.showView());
  $('#grid-end').addEventListener('click',()=>grid?.showView('end'));
  $('#grid-all').addEventListener('click',()=>grid?.showView('all'));
  canvas.addEventListener('wheel',e=>{
    if(!grid || e.ctrlKey || e.metaKey || !e.deltaY)return;
    e.preventDefault();
    grid.zoomAt(e.offsetX,e.offsetY,-Math.sign(e.deltaY));
  },{passive:false});
  canvas.addEventListener('pointerdown',e=>{
    if(!e.isPrimary || e.button!==0)return;
    canvas.setPointerCapture(e.pointerId);
    drag = {id:e.pointerId,x:e.clientX,y:e.clientY};
  });
  canvas.addEventListener('pointermove',e=>{
    if(drag?.id!==e.pointerId)return;
    grid?.pan(e.clientX-drag.x,e.clientY-drag.y);
    drag.x=e.clientX;drag.y=e.clientY;
  });
  canvas.addEventListener('lostpointercapture',()=>{drag=null;});
  canvas.addEventListener('keydown',e=>{
    const move = {ArrowLeft:[70,0],ArrowRight:[-70,0],ArrowUp:[0,70],ArrowDown:[0,-70]}[e.key];
    if(move)grid?.pan(...move);
    else if(['+','=','-'].includes(e.key))zoom(e.key==='-'?-1:1);
    else if(e.key==='Home')grid?.showView();
    else return;
    e.preventDefault();
  });
  document.addEventListener('visibilitychange',()=>{
    if(document.hidden) { catchUpSilently = true; stopRitual(); grid?.pause(); }
    else {
      if(page==='home') grid?.resume();
      void backgroundRefresh();
    }
  });
  motion.addEventListener?.('change',()=>{if(motion.matches)stopRitual();});
  window.addEventListener('hashchange',safe(async()=>{const next=location.hash.slice(1);if($('#page-'+next))await navigate(next);}));
  window.addEventListener('resize',()=>{grid?.resize();if(activeRitual)ritualGrid?.resize();});
  new ResizeObserver(()=>grid?.resize()).observe($('#canvas-wrap'));
  management=new window.FortuneManagement.Controller({document,api,today,notify:toast,confirm:message=>confirm(message),onRefresh:()=>refresh({includeManagement:false})});
  management.init();
  async function backgroundRefresh(){
    if(document.hidden || !S || $('dialog[open]'))return;
    if(busy || backgroundBusy) { backgroundPending=true; return; }
    backgroundPending=false;
    backgroundBusy=true;
    try {await refresh({background:true});}
    catch(_){$('#management-home').innerHTML='<p class="notice">暂时无法连接本地服务，页面保留上次数据。服务恢复后会自动重试。</p>';}
    finally{
      backgroundBusy=false;
      if(backgroundPending && !busy)void backgroundRefresh();
    }
  }
  setInterval(backgroundRefresh,15000);
  window.addEventListener('focus',backgroundRefresh);
  (async()=>{
    $('#tx-date').value=today();$('#tx-date').max=today();$('#analysis-anchor').value=today();$('#analysis-anchor').max=today();
    await refresh();fillSelects();setType('expense');render();
    const next=location.hash.slice(1);if(next&&$('#page-'+next))await navigate(next);
    if(!S.settings)startOnboarding();
    try {
      if (typeof window.EventSource === 'function') {
        const events = new window.EventSource('/api/light-events');
        events.onopen = events.onmessage = () => { void backgroundRefresh(); };
      }
    } catch (_) { /* scheduled refresh works without a stream */ }
  })().catch(reportError);
})();
