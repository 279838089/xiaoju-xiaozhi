#!/usr/bin/env node
/*
 * 前端回归测试：在 Node 的 vm 沙箱里运行 assets/web/index.html 中的脚本，
 * 用 window.XiaoJu.patch() 驱动小橘子的全部状态（待机 / 聆听 / 思考 / 说话 /
 * 20 种情绪 / 打盹 / 断网 / 面板开合 / 竖屏），检查每一帧是否抛出运行时错误。
 *
 * 用法：node tools/frontcheck.js [index.html 路径]
 */
'use strict';
const vm = require('vm');
const fs = require('fs');
const path = require('path');

const htmlPath = process.argv[2] || path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'web', 'index.html');
const html = fs.readFileSync(htmlPath, 'utf8');
const m = html.match(/<script>([\s\S]*)<\/script>/);
if (!m) throw new Error('index.html 里没有找到 <script>');
const script = m[1];

const EMOTIONS = [
  'neutral', 'happy', 'laughing', 'funny', 'sad', 'angry', 'crying', 'loving',
  'embarrassed', 'surprised', 'shocked', 'thinking', 'winking', 'cool',
  'relaxed', 'delicious', 'kissy', 'silly', 'confident', 'confused'
];

/** 假的 <img>：沙箱里不做真实解码，当作已加载完成 */
function FakeImage() {
  this.complete = true;
  this.naturalWidth = 768;
  this.naturalHeight = 768;
  this.src = '';
}

/** 建一个浏览器环境：canvas 的 2D context 是 Proxy，所有绘制调用都是空操作 */
function createEnv(opts) {
  const o = opts || {};
  const errors = [];
  const listeners = {};
  let rafQueue = [];
  let now = 0;
  const noop = function () {};
  const grad = { addColorStop: noop };
  const ctx = new Proxy({}, {
    get(t, p) {
      if (p === 'measureText') return (s) => ({ width: String(s).length * 15 });
      if (p === 'createLinearGradient' || p === 'createRadialGradient') return () => grad;
      if (p in t) return t[p];
      return noop;
    },
    set(t, p, v) { t[p] = v; return true; }
  });
  const canvasEl = { getContext: () => ctx, width: 0, height: 0, style: {}, addEventListener: noop };
  const document = {
    getElementById: (id) => (id === 'stage' ? canvasEl : null),
    title: '',
    documentElement: {}
  };
  const consoleStub = {
    log: noop,
    warn: noop,
    error: (msg) => errors.push('console.error: ' + msg)
  };
  const sandbox = {
    innerWidth: o.width || 891,
    innerHeight: o.height || 412,
    devicePixelRatio: o.dpr || 2,
    addEventListener: (ev, fn) => { (listeners[ev] = listeners[ev] || []).push(fn); },
    document, location: { search: '' }, navigator: {},
    console: consoleStub, URLSearchParams, Image: FakeImage,
    requestAnimationFrame: (cb) => { rafQueue.push(cb); return rafQueue.length; },
    performance: { now: () => now },
    setTimeout: () => 0, clearTimeout: noop, setInterval: () => 0, clearInterval: noop
  };
  const context = vm.createContext(sandbox);
  vm.runInContext('var window = globalThis;', context);   // 浏览器里 window === 全局对象
  vm.runInContext(script, context, { filename: 'index.html' });

  /** 推进 n 帧（每帧 16ms），捕获帧内异常 */
  function step(frames) {
    for (let i = 0; i < frames; i++) {
      const q = rafQueue;
      rafQueue = [];
      if (!q.length) { errors.push('第 ' + i + ' 帧时 rAF 队列为空（动画循环中断了）'); return; }
      now += 16;
      for (const cb of q) {
        try { cb(now); } catch (e) { errors.push('frame ' + i + ': ' + ((e && e.stack) || e)); }
      }
    }
  }
  function patch(obj) {
    vm.runInContext('window.XiaoJu.patch(' + JSON.stringify(obj) + ')', context);
  }
  function call(code) {
    return vm.runInContext('window.XiaoJu.' + code, context);
  }
  function resize(width, height) {
    sandbox.innerWidth = width;
    sandbox.innerHeight = height;
    for (const fn of listeners.resize || []) fn();
  }
  return { step, patch, call, resize, errors, alive: () => call('alive()') };
}

let failed = 0;
function scenario(name, fn) {
  const env = createEnv();
  try {
    fn(env);
  } catch (e) {
    env.errors.push('scenario threw: ' + ((e && e.stack) || e));
  }
  const tag = env.errors.length ? 'FAIL' : ' ok ';
  console.log('[' + tag + '] ' + name + (env.errors.length ? '  errors=' + env.errors.length : ''));
  env.errors.slice(0, 5).forEach((x) => console.log('        ! ' + x));
  if (env.errors.length) failed++;
}

// 1) 完整对话流程：待机 → 聆听 → 思考 → 说话 → 各种情绪 → 待机 → 打盹 → 断网 → 重连
scenario('完整对话流程', (env) => {
  env.step(120);                                            // 待机
  env.patch({ state: 'listening', mic: 0.4, emotion: 'neutral', subtitle: '', vol: 0 });
  env.step(40);
  env.patch({ state: 'thinking', subtitle: '你好小智，今天天气怎么样？' });
  env.step(40);
  env.patch({ state: 'speaking', emotion: 'happy', vol: 0.6, subtitle: '今天多云，22 度。' });
  env.step(40);
  env.patch({ emotion: 'angry', subtitle: '哼！' }); env.step(15);
  env.patch({ emotion: 'sad' }); env.step(15);
  env.patch({ emotion: 'surprised' }); env.step(15);
  env.patch({ state: 'idle', subtitle: '', vol: 0, emotion: 'neutral' });
  env.step(30);
  env.patch({ sleepy: true }); env.step(30);
  env.patch({ sleepy: false, connected: false, state: 'error', error: '网络异常：测试', emotion: 'neutral' });
  env.step(30);
  env.patch({ state: 'connecting', error: '' }); env.step(10);
  env.patch({ connected: true, state: 'idle', error: '' }); env.step(20);
});

// 2) 像素营地面板：一镜到底展开 → 停留翻页 → 收回
scenario('营地屏保开合', (env) => {
  env.step(30);
  env.patch({
    battery: 86, charging: true, wifi: 3, rounds: 12,
    weather: { city: '深圳市', label: '晴', temp: 22, kind: 'clear' },
    history: [
      { u: '今天天气怎么样？', a: '今天多云，22 度。' },
      { u: '帮我定一个十分钟的闹钟', a: '好的，十分钟后叫你。' }
    ]
  });
  env.call('showInfo()');
  env.step(280);                                            // opening 4.2s → camp
  env.step(800);                                            // 停留并自动翻页
  env.call('hideInfo()');
  env.step(240);                                            // closing 3.6s → eyes
  env.step(30);
});

// 3) 营地天气场景：晴 / 多云 / 雨（撑伞）/ 雪
for (const kind of ['clear', 'cloudy', 'rain', 'snow', 'fog', 'storm']) {
  scenario('营地天气=' + kind, (env) => {
    env.patch({ weather: { city: '深圳市', label: kind, temp: 10, kind } });
    env.call('showInfo()');
    env.step(300);
  });
}

// 4) 20 种情绪逐个说话
for (const e of EMOTIONS) {
  scenario('情绪=' + e, (env) => {
    env.patch({ state: 'speaking', emotion: e, vol: 0.6, subtitle: '测试 ' + e });
    env.step(25);
  });
}

// 5) 摄像头有人靠近（视线跟随）与离开
scenario('摄像头 presence 视线跟随', (env) => {
  env.step(20);
  env.patch({ presence: true, lookX: 0.8, lookY: 0.3 });
  env.step(30);
  env.patch({ lookX: 0.2, lookY: 0.7 });
  env.step(30);
  env.patch({ presence: false });
  env.step(20);
});

// 6) 竖屏摆放（画面旋转 90°）与窗口尺寸变化
scenario('竖屏 / resize', (env) => {
  env.step(30);
  env.resize(412, 891);
  env.step(30);
  env.patch({ state: 'speaking', emotion: 'happy', vol: 0.5, subtitle: '竖屏说话测试' });
  env.step(30);
  env.resize(1280, 720);
  env.step(30);
});

// 7) 长时间待机（走完随机小情绪 / 眨眼 / 打盹）与脚本存活检查
scenario('长时间待机 + alive()', (env) => {
  env.step(1200);
  const alive = env.alive();
  if (!/^\d+\|$/.test(alive)) env.errors.push('alive() 返回异常: ' + alive);
  if (parseInt(alive, 10) < 1200) env.errors.push('帧计数不对: ' + alive);
});

// 8) 图片角色（赛罗 / 小火龙）：全状态 + 20 情绪 + 招牌动作 + 营地转场 + 切回默认
for (const id of ['zero', 'charmander']) {
  scenario('图片角色=' + id + ' 全状态', (env) => {
    env.patch({ character: id });
    env.step(30);                                                       // 待机
    env.patch({ state: 'listening', mic: 0.5 }); env.step(30);          // 聆听
    env.patch({ state: 'thinking', subtitle: '你好小智，今天天气怎么样？' }); env.step(30);
    env.patch({ state: 'speaking', emotion: 'neutral', vol: 0.6, subtitle: '今天多云，22 度。' });
    env.step(30);
    env.patch({ vol: 0 }); env.step(20);                                // 闭嘴帧 / 静音
    for (const e of EMOTIONS) { env.patch({ emotion: e, vol: 0.5 }); env.step(12); }
    env.patch({ state: 'idle', subtitle: '', vol: 0, emotion: 'neutral' });
    env.step(40);                                                       // 说完的 happy 余韵
    env.step(1100);                                                     // 待机 >17s：触发 special 招牌动作
    env.patch({ sleepy: true }); env.step(40);                          // 打盹
    env.patch({ sleepy: false, presence: true, lookX: 0.8, lookY: 0.3 }); env.step(30);
    env.patch({ presence: false, connected: false, state: 'error', error: '网络异常：测试' });
    env.step(30);                                                       // 断网 XX 眼
    env.patch({ state: 'connecting', error: '' }); env.step(10);
    env.patch({ connected: true, state: 'idle', error: '' }); env.step(20);
    env.call('showInfo()'); env.step(300);                              // 一镜到底 → 营地
    env.call('hideInfo()'); env.step(260);                              // 收回 → 角色
    env.patch({ character: 'xiaoju' }); env.step(20);                   // 切回默认猫脸
  });
  scenario('图片角色=' + id + ' 竖屏', (env) => {
    env.patch({ character: id });
    env.resize(412, 891);
    env.step(30);
    env.patch({ state: 'speaking', emotion: 'happy', vol: 0.5, subtitle: '竖屏测试' });
    env.step(30);
  });
}
scenario('非法角色名回落到默认', (env) => {
  env.patch({ character: 'not-a-character' });
  env.step(20);
  if (env.call('alive()').indexOf('|') < 0) env.errors.push('alive 异常');
});

console.log(failed === 0 ? '\nALL OK' : '\nFAILED: ' + failed + ' scenario(s)');
process.exit(failed === 0 ? 0 : 1);
