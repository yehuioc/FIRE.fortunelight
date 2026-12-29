// Exercise the shipped controller and canvas engine without a browser or real ledger.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const frontend = filename => fs.readFileSync(path.join(__dirname, '../frontend', filename), 'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));
const deferred = () => {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
};

class Element {
  constructor(id = '') {
    this.id = id;
    this.value = '';
    this.textContent = '';
    this.options = [];
    this.dataset = {};
    this.listeners = {};
    this.style = { setProperty() {} };
    this.classList = { toggle() {}, remove() {} };
    this.parentElement = { getBoundingClientRect: () => ({width:600,height:220}) };
    this.paint = { fills:0, rings:0 };
  }
  set innerHTML(value) {
    this.html = value;
    this.options = [...value.matchAll(/<option value="([^"]*)"/g)].map(([,value]) => ({value}));
  }
  get innerHTML() { return this.html || ''; }
  setAttribute() {}
  addEventListener(type, listener) { (this.listeners[type] ??= []).push(listener); }
  async emit(type, event = {}) {
    for (const listener of this.listeners[type] || []) {
      await listener({target:this,preventDefault(){},...event});
    }
  }
  focus() {}
  contains(node) { return node === this; }
  showModal() { this.open = true; }
  close() { this.open = false; }
  closest() { return this; }
  getContext() {
    const noOp = () => {};
    const gradient = () => ({addColorStop:noOp});
    return {
      setTransform:noOp, beginPath:noOp, rect:noOp, fill:noOp, stroke:noOp,
      fillRect:() => this.paint.fills++,
      strokeRect:noOp, arc:() => this.paint.rings++,
      createLinearGradient:gradient, createRadialGradient:gradient,
    };
  }
}

function fixture() {
  const nodes = {};
  const html = frontend('index.html');
  for (const [,id] of html.matchAll(/\bid="([^"]+)"/g)) nodes['#'+id] = new Element(id);
  nodes['#ritual-overlay'].hidden = true;
  let now = 0, frameId = 0, state, postReply, pendingRead, connection;
  const frames = new Map(), intervals = [], plays = [], posts = [], sounds = [];
  const motion = new Element();
  motion.matches = false;
  const document = new Element();
  document.body = new Element();
  document.documentElement = new Element();
  document.hidden = false;
  const dialogs = () => Object.values(nodes).filter(node => node.open);
  document.querySelector = selector => selector === 'dialog[open]' ? dialogs()[0] || null : nodes[selector] ??= new Element();
  document.querySelectorAll = selector => selector === 'dialog[open]' ? dialogs() : [];
  const el = id => document.querySelector('#'+id);
  const response = (body, ok = true) => ({ok,text:async () => JSON.stringify(body)});
  const stats = (lit = 0, exact = lit) => ({
    total_cells:2400,future_cells:2400,lit_count:lit,income_lit:lit,asset_lit:0,
    freedom_days_bought:lit,freedom_days_exact:exact,cost_ready:true,
  });
  const transaction = (id, type, amount) => ({id,type,amount,occurred_on:'2026-12-12',note:'Test '+id,category_id:'uncategorized',nature:'unset'});
  const phone = (id, animation, from, to, equivalent_hours) => ({
    id,animation,lit_before:from,lit_after:to,delta:to-from,equivalent_hours,
    title:id,detail:'手机端收据',
  });
  const snapshot = {
    settings:{sound_enabled:true,ritual_enabled:true,theme:'paper'},version:'test',
    stats:stats(),revision:1,transactions:[],transaction_count:0,presets:[],
    habits:{weekly_review:{available:false},grid:[],achievements:[],frequent_presets:[]},
    categories:{uncategorized:'未分类'},natures:{unset:'未设定'},
    phone_events:[phone('old','light_up',0,0,1)],
  };
  state = snapshot;
  const window = {
    addEventListener(){}, scrollTo(){}, matchMedia:() => motion,
    EventSource:class { constructor(url) { assert.equal(url,'/api/light-events'); connection=this; } },
    FortuneManagement:{Controller:class {init(){} reload(){}}},
  };
  const context = {
    window, document, history:{replaceState(){}},location:{hash:''},
    crypto:require('node:crypto').webcrypto, matchMedia:() => motion,
    performance:{now:() => now}, ResizeObserver:class {observe(){}},
    requestAnimationFrame:callback => { const id = ++frameId; frames.set(id,callback); return id; },
    cancelAnimationFrame:id => frames.delete(id),
    setInterval:callback => intervals.push(callback), setTimeout:() => 1, clearTimeout(){},
    URLSearchParams,
    fetch:async (route,{method,body}) => {
      if (route==='/api/state') return pendingRead ? pendingRead.promise : response(state);
      if (route==='/api/transactions' && method==='POST') {
        posts.push(JSON.parse(body));
        return postReply;
      }
      if (route.startsWith('/api/transactions?')) return response({transactions:[],total:0});
      if (route==='/api/backup/preview') return response({stats:stats(),source:'Fortune'});
      if (route==='/api/backup/restore') return response({recovery_backup:'test'});
      throw new Error('Unexpected route '+route);
    },
  };
  vm.createContext(context);
  vm.runInContext(frontend('grid.js'),context);
  for (const name of ['lightUp','extinguish','animateCloseup']) {
    const implementation = window.LifeGrid.prototype[name];
    window.LifeGrid.prototype[name] = function(...args) {
      assert.equal(this.canvas.id,'ritual-grid');
      plays.push([name,...args]);
      return implementation.apply(this,args);
    };
  }
  for (const name of ['ignite','extinguish','celebrateChord']) {
    window.RitualAudio.prototype[name] = () => sounds.push(name);
  }
  window.LifeGrid = class extends window.LifeGrid {
    constructor(...args) {
      super(...args);
      el(args[0].id).engine = this;
    }
  };
  vm.runInContext(frontend('app.js'),context);

  return {
    el,document,motion,stats,transaction,phone,response,posts,plays,sounds,
    set state(value) { state=value; }, get state() { return state; },
    set read(value) { pendingRead=value; },
    set reply(value) { postReply=value; },
    get pendingFrames() { return frames.size; },
    async advance(milliseconds) {
      const end = now + milliseconds;
      while (now < end) {
        now = Math.min(end,now+16);
        for (const [id,callback] of [...frames]) {
          if (frames.delete(id)) callback(now);
        }
        await Promise.resolve();
      }
    },
    async signal() { connection.onmessage({data:'{}'}); await tick(); },
    poll:() => intervals[0](),
    async navigate(page) {
      const target = new Element();
      target.dataset.page=page;
      await document.emit('click',{target});
      await tick();
    },
    async submit(amount,type='expense') {
      const target = new Element();
      target.dataset.type=type;
      await document.emit('click',{target});
      el('tx-amount').value=String(amount);
      await el('entry-form').emit('submit');
    },
  };
}

async function fixedMap() {
  const f = fixture();
  await tick();
  const canvas = f.el('grid'), grid = canvas.engine;
  const data = {total_cells:29220,past_cells:7424,registration_days:[{age:209},{age:1},{age:0},{age:1},{age:8000}],
    future_cells:21796,lit_count:70,asset_lit:49,income_lit:21};
  grid.setData(data);
  const size = (width,height) => {
    canvas.parentElement.getBoundingClientRect = () => ({width,height});
    grid.resize();
  };
  const coordinates = () => [grid.cols,grid.rows,...[0,7215,7424,7493,29219].map(i =>
    [Math.floor(i/grid.cols),i%grid.cols])];
  const map = coordinates();
  size(1600,892);
  await f.el('expand-grid').emit('click');
  assert.deepEqual(coordinates(),map);
  for (const i of [7424,7493]) {
    const {cx,cy} = grid.cellCenter(i);
    assert(cx>0 && cx<1600 && cy>0 && cy<892);
    assert.equal(grid.indexAt(cx,cy),i);
  }
  const centered = grid.indexAt(800,446);
  for (let i=0;i<4;i++) {
    await f.el('grid-minus').emit('click');
    assert.deepEqual(coordinates(),map);
    assert.equal(grid.indexAt(800,446),centered);
  }
  const x=633,y=310, day=grid.indexAt(x,y);
  const norm=()=>[(x-grid.grid.x)/grid.pitch,(y-grid.grid.y)/grid.pitch];
  const anchor=norm();
  for (const deltaY of [-120,-120,120,-120]) {
    await canvas.emit('wheel',{deltaY,offsetX:x,offsetY:y});
    assert.deepEqual(coordinates(),map);
    assert.equal(grid.indexAt(x,y),day);
    assert(norm().every((v,i)=>Math.abs(v-anchor[i])<1e-8));
  }
  grid.pan(180,60);
  const panned=grid.indexAt(800,446);
  size(550,350);
  await f.el('expand-grid').emit('click');
  assert.equal(grid.indexAt(275,175),panned);
  assert.deepEqual(coordinates(),map);
  grid.setData({...data,lit_count:69,income_lit:20});
  assert.equal(grid.indexAt(275,175),panned);
  await f.el('grid-end').emit('click');
  assert.equal(grid.indexAt(275,175),7492);
  await f.el('grid-focus').emit('click');
  assert.equal(grid.indexAt(275,175),7424);
  await f.el('grid-all').emit('click');
  for (const [w,h] of [[320,210],[1600,892],[740,350]]) {
    size(w,h);
    assert.deepEqual(coordinates(),map);
    assert(grid.grid.x>=0 && grid.grid.y>=0 && grid.grid.w<=w && grid.grid.h<=h);
  }
  for (const theme of ['midnight','paper']) {
    grid.setTheme(theme);
    const {past,tracked,unlit,asset,gold}=grid.colors;
    assert.equal(new Set([past,tracked,unlit,asset,gold]).size,5);
    const channel=(hex,i)=>parseInt(hex.slice(i,i+2),16);
    assert(Math.abs(channel(past,3)-channel(unlit,3))>=40);
    const colors=[];
    grid.drawGrid({...canvas.getContext(),rect(x,y,w,h){colors[grid.indexAt(x+w/2,y+h/2)]=this.fillStyle;}});
    assert.equal(colors.filter(Boolean).length,29220);
    assert.equal(colors.filter(c=>c===tracked).length,2);
    assert.equal(colors[7216],past);
    assert.deepEqual([7214,7215,7423,7424,7472,7473,7492,7493].map(i=>colors[i]),
      [past,tracked,tracked,asset,asset,gold,gold,unlit]);
  }
  const stage = new grid.constructor(f.el('ritual-grid'));
  stage.resize();
  stage.setData(data);
  assert.deepEqual([stage.cols,stage.rows],[grid.cols,grid.rows]);
  assert.equal(stage.indexAt(stage.cellCenter(7424).cx,stage.cellCenter(7424).cy),7424);
  await f.advance(100);
  assert.equal(f.pendingFrames,0);
}

async function run() {
  await fixedMap();
  const f = fixture();
  const {el, stats, transaction, phone, response, posts, plays, sounds} = f;
  const receipt = (id, animation, from, to, hours, rest={}) => ({
    ...phone(String(id),animation,from,to,hours),
    transaction:transaction(id,animation==='light_up'?'income':'expense',10),
    stats:stats(to,to===0 ? .2 : to+.08),
    ...rest,
  });
  await tick();
  await f.advance(80);
  assert.equal(el('ritual-overlay').hidden,true);
  assert.equal(f.pendingFrames,0,'idle main canvas does not spin RAF');
  assert.equal(el('grid').engine.colors.bg,'#f2ede2');

  // The POST result immediately drives the real ledger view, even while GET is stalled.
  const stalled = deferred();
  f.read=stalled;
  const smallExpense = receipt(1,'extinguish',0,0,.25);
  f.reply=response(smallExpense);
  await f.submit(10);
  assert.equal(el('submit-tx').disabled,false);
  assert.equal(el('ritual-overlay').hidden,false);
  assert.match(el('recent-list').innerHTML,/Test 1/);
  assert.equal(el('ritual-time').textContent,'花掉 15 分钟自由时间');
  assert.equal(el('ritual-count').textContent,'完整灯格 0');
  assert.deepEqual(plays.at(-1),['animateCloseup',false]);
  await f.advance(480);
  assert.equal(el('grid').engine.litCount,0);
  assert.equal(el('ritual-grid').engine.litCount,0);
  assert(el('ritual-grid').paint.rings > 0,'close-up painted impact rings on the real canvas');
  assert(sounds.includes('extinguish'));
  assert.equal(el('grid').engine.colors.bg,'#f2ede2','stage colors are independent of the real grid');

  const severalDays = receipt(2,'light_up',0,3,74);
  f.reply=response(severalDays);
  await f.submit(100,'income');
  assert.deepEqual(plays.at(-1),['lightUp',0,3]);
  assert.equal(el('grid').engine.litCount,3);
  assert.equal(el('ritual-grid').engine.litCount,0);
  assert.match(el('ritual-time').textContent,/3 天 2 小时/);
  await f.advance(255);
  assert.equal(el('ritual-grid').engine.litCount,1,'initial zoom followed by successive ignition');
  await f.advance(145);
  assert.equal(el('ritual-grid').engine.litCount,2);
  f.state={...f.state,stats:severalDays.stats,revision:3,transactions:[severalDays.transaction,smallExpense.transaction]};
  f.read=null;
  // A previously started GET cannot roll the accepted POST back to zero.
  stalled.resolve(response({...f.state,stats:stats(),revision:1,transactions:[]}));
  await tick();
  assert.equal(el('grid').engine.litCount,3);
  assert.equal(el('ritual-overlay').hidden,false);
  await el('skip-ritual').emit('click');
  assert.equal(el('ritual-overlay').hidden,true);
  assert.equal(el('grid').engine.litCount,3);

  const extinguished = receipt(3,'extinguish',3,1,50);
  f.state={...f.state,stats:extinguished.stats,revision:4,transactions:[extinguished.transaction,...f.state.transactions]};
  f.reply=response(extinguished);
  await f.submit(70);
  assert.deepEqual(plays.at(-1),['extinguish',1,3]);
  await f.advance(260);
  assert.equal(el('ritual-grid').engine.litCount,2,'extinguishes from the end of the range');
  assert.equal(el('grid').engine.litCount,1);
  await f.advance(1500);
  assert.equal(el('ritual-overlay').hidden,true);
  assert.equal(f.pendingFrames,0);

  const recalibrated = receipt(4,'extinguish',1,6,null,{recalibrated:true,exact_delta:5});
  f.state={...f.state,stats:recalibrated.stats,revision:5,transactions:[recalibrated.transaction,...f.state.transactions]};
  f.reply=response(recalibrated);
  await f.submit(10);
  assert.deepEqual(plays.at(-1),['animateCloseup',false]);
  assert.equal(el('ritual-time').textContent,'自由时间暂无法折算');
  assert.match(el('ritual-detail').textContent,/基准同时更新/);
  assert.equal(el('grid').engine.litCount,6);
  await f.navigate('history');
  assert.equal(el('ritual-overlay').hidden,true);
  await f.navigate('home');
  assert.equal(el('ritual-overlay').hidden,true);

  // A slow or lost HTTP response can retry the same key without replaying the effect.
  const playCount = plays.length;
  f.reply=response({detail:'网络失败'},false);
  await f.submit(18);
  const retryKey = posts.at(-1).entry_key;
  assert.equal(el('tx-amount').value,'18');
  assert.equal(el('error-banner').textContent,'网络失败');
  f.reply=response({...recalibrated,replayed:true});
  await f.submit(18);
  assert.equal(posts.at(-1).entry_key,retryKey);
  assert.equal(plays.length,playCount);

  // Phone event batches arrive through EventSource, then polling rereads the same IDs.
  const incoming = phone('phone-A','light_up',6,7,29);
  const spending = phone('phone-B','extinguish',7,7,.5);
  f.state={...f.state,stats:stats(7,7.5),revision:6,phone_events:[...f.state.phone_events,incoming,spending]};
  await f.signal();
  assert.equal(el('grid').engine.litCount,7);
  assert.deepEqual(plays.at(-1),['lightUp',6,7]);
  await f.advance(980);
  assert.deepEqual(plays.at(-1),['animateCloseup',false]);
  assert.equal(el('ritual-time').textContent,'花掉 30 分钟自由时间');
  const playCountAfterPhone = plays.length;
  await f.poll();
  assert.equal(plays.length,playCountAfterPhone);
  await f.advance(2000);
  assert.equal(el('ritual-overlay').hidden,true);

  await f.navigate('history');
  const historyEvent = phone('phone-off-home','extinguish',7,6,24);
  f.state={...f.state,stats:stats(6),revision:7,phone_events:[...f.state.phone_events,historyEvent]};
  await f.signal();
  await f.navigate('home');
  assert.equal(plays.length,playCountAfterPhone,'visiting home does not replay other pages');
  f.document.hidden=true;
  await f.document.emit('visibilitychange');
  const hiddenEvent = phone('phone-hidden','light_up',6,6,.1);
  f.state={...f.state,phone_events:[...f.state.phone_events,hiddenEvent]};
  await f.signal();
  f.document.hidden=false;
  await f.document.emit('visibilitychange');
  await tick();
  assert.equal(plays.length,playCountAfterPhone,'returning to the visible tab does not replay a backlog');

  const restoreInput=el('restore-file');
  restoreInput.files=[{size:10,text:async () => '{}'}];
  await restoreInput.emit('change');
  f.state={...f.state,phone_events:[phone('from-restored-backup','extinguish',6,5,24)]};
  await el('confirm-restore').emit('click');
  assert.equal(plays.length,playCountAfterPhone,'backup state is a new silent baseline');
  await f.poll();
  assert.equal(plays.length,playCountAfterPhone);

  const reduced=receipt(5,'light_up',6,6,2);
  f.state={...f.state,stats:reduced.stats,transactions:[reduced.transaction]};
  f.reply=response(reduced);
  f.motion.matches=true;
  await f.submit(10,'income');
  assert.equal(el('ritual-overlay').hidden,true);
  assert.equal(plays.length,playCountAfterPhone);
  assert.match(el('toast').innerHTML,/买回 2 小时/);
  await tick();
  f.motion.matches=false;
  f.state={...f.state,settings:{...f.state.settings,ritual_enabled:false}};
  await f.poll();
  const disabled=receipt(6,'extinguish',6,6,0);
  f.state={...f.state,stats:disabled.stats,transactions:[disabled.transaction]};
  f.reply=response(disabled);
  await f.submit(10);
  assert.equal(plays.length,playCountAfterPhone);
  assert.match(el('toast').innerHTML,/变化 0 秒/);
  await tick();

  f.state={...f.state,settings:{...f.state.settings,ritual_enabled:true}};
  await f.poll();
  const large=receipt(7,'light_up',6,2200,2194*24);
  f.state={...f.state,stats:large.stats,transactions:[large.transaction]};
  f.reply=response(large);
  await f.submit(50,'income');
  await f.advance(300);
  assert(el('ritual-grid').engine.animations.size <= 44,'large waves have bounded per-frame overlays');
  assert.equal(el('grid').engine.litCount,2200);
  await f.advance(1700);
  assert.equal(el('ritual-overlay').hidden,true);
  assert.equal(f.pendingFrames,0);

  el('ritual-grid').engine.draw = () => { throw new Error('canvas unavailable'); };
  const brokenCanvas=receipt(8,'extinguish',2200,2199,24);
  f.state={...f.state,stats:brokenCanvas.stats,transactions:[brokenCanvas.transaction]};
  f.reply=response(brokenCanvas);
  await f.submit(32);
  await f.advance(50);
  assert.equal(el('grid').engine.litCount,2199);
  assert.equal(el('ritual-overlay').hidden,true);
  assert.equal(el('submit-tx').disabled,false);
  assert.match(el('toast').innerHTML,/灯阵动画未完成/);
  console.log('PASS desktop lighting: true grid, finite waves and closeups, concurrent refresh, replay/retry, phone batches, visibility, restore, reduced motion, renderer failure.');
}

run().catch(error => { console.error(error); process.exitCode=1; });
