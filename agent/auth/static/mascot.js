/**
 * Nion 小家伙 —— echonion.org 上所有 Nion 页面共用的吉祥物（App 图标：珊瑚红方块 + 两颗奶白圆点眼睛）。
 *
 * 用法：页面放一个 <div class="nion-mascot" data-mood="..."></div>，再在它后面引入本脚本。
 * 尺寸由页面 CSS 定（width / height），默认 64px。
 *
 * data-mood（不写 = 平常）：
 *   happy  成功页：笑眼迎人（^ ^），不跳
 *   wink   邀请页：进来先朝你眨一只眼，之后眨眼时常常只眨一只
 *   oops   出错页：歪着头、眼睛往上瞟，像在想「咦？」
 *
 * 页面元素可以带：
 *   data-nion-download  点击时开心一下
 * 输入框获得焦点时，它会看着输入框。
 *
 * 对外：window.NionMascot.cheer() 让它开心一下（例如复制成功）。
 *
 * 互动：跟着鼠标看、随机眨眼、闲置犯困、深夜默认犯困、点一下跳、
 * 拖拽变形、一直招惹会生气、在它附近来回猛晃鼠标会晕（眼珠打转、头顶星星绕圈）。
 *
 * 所有动画在同一个 requestAnimationFrame 循环里按真实时间算（帧率跟屏幕走），
 * 没东西在动时循环自己停掉，有事再 kick() 叫醒，页面静止时不耗电。
 */
(() => {
const host = document.querySelector(".nion-mascot");
const mood = host.dataset.mood || "";
const still = matchMedia("(prefers-reduced-motion: reduce)").matches;

// ── 样式：组件自带，页面只管尺寸 ──
const style = document.createElement("style");
style.textContent = `
  /* 默认 64px，页面可用自己的 CSS 覆盖（:where 不加权重）。transform-origin 在底边：压扁、拉长、歪头都以「脚」为支点 */
  :where(.nion-mascot) { width: 64px; height: 64px; }
  .nion-mascot {
    position: relative; flex: none; cursor: pointer; -webkit-tap-highlight-color: transparent;
    will-change: transform; transform-origin: 50% 100%;
    touch-action: none; user-select: none; -webkit-user-select: none;
  }
  .nion-mascot.grabbing { cursor: grabbing; }
  /* 拖拽时身体会被拉出方块外：画布四周各多留 80 单位（viewBox -80..272），元素同比放大并往左上挪，
     方块本身正好落在 .nion-mascot 里。SVG 不接事件，不会挡住旁边的文字和按钮 */
  .nion-mascot svg {
    position: absolute; left: -41.667%; top: -41.667%; width: 183.333%; height: 183.333%;
    display: block; pointer-events: none; overflow: visible;
  }
  /* 晕的时候头顶绕圈的星星：位置由逐帧循环算（绕椭圆转，转到后面时变小变淡） */
  .nion-mascot .stars { display: none; }
`;
document.head.append(style);

// ── 图形（192 画布；App 图标里两眼圆心 67.5 / 147、y 101、r 31）──
//   body   身体：圆角方块轮廓采样成一圈点，每帧按拖拽位移逐点挪（见 bodyPath）
//   open   平时的眼睛：圆角矩形，圆角 = 半高，满高时是圆；眨眼时变矮但两端始终圆头
//   犯困   和被拽着时同一种眯眼：胶囊眼整体变矮、两端仍是圆头（见 frame 里的 open）
//   brow   生气的眉压：和身体同色的斜块，压住两眼内侧上角，成倒八字怒目
//   happy  笑眼 ^ ^：圆眼先压成横线，再弯成 ^，两段无缝衔接
//   stars  晕的时候头顶绕圈的三颗星星（晕的时候眼睛本身是圆眼缩小、绕小圈打转）
// 五角星（中心在原点，外径 16、内径 7.5，圆角由描边 linejoin 给）
const STAR = (() => {
  let d = "";
  for (let i = 0; i < 10; i++) {
    const r = i % 2 ? 7.5 : 16, a = -Math.PI / 2 + i * Math.PI / 5;
    d += (i ? "L" : "M") + (r * Math.cos(a)).toFixed(2) + " " + (r * Math.sin(a)).toFixed(2);
  }
  return d + "Z";
})();
host.setAttribute("role", "img");
host.setAttribute("aria-label", "Nion");
host.innerHTML = `<svg viewBox="-80 -80 352 352">
  <path class="body"/>
  <g class="eyes" fill="#FBF4E8">
    <g class="open">
      <rect class="eye" x="36.5" y="70" width="62" height="62" rx="31"/>
      <rect class="eye" x="116" y="70" width="62" height="62" rx="31"/>
    </g>
    <polygon class="brow" display="none"/><polygon class="brow" display="none"/>
    <g class="happy" fill="none" stroke="#FBF4E8" stroke-width="15" stroke-linecap="round" display="none"><path/><path/></g>
  </g>
  <g class="stars">${('<path fill="#FFD25E" stroke="#FBF4E8" stroke-width="4" stroke-linejoin="round" d="' + STAR + '"/>').repeat(3)}</g>
</svg>`;
const $ = sel => host.querySelector(sel);
const $$ = sel => [...host.querySelectorAll(sel)];
const body = $(".body"), eyes = $(".eyes"), openEyes = $(".open");
const eyeEls = $$(".eye"), brows = $$(".brow");
const happyEyes = $(".happy"), arcs = $$(".happy path");
const starsG = $(".stars"), stars = $$(".stars path");

// ── 状态 ──
// 视线：目标 (tx, ty) 与当前 (x, y)，单位是 192 画布
let tx = 0, ty = 0, x = 0, y = 0;
// 视线的「静止位」：鼠标离开窗口后回到这里。出错页往左上瞟，像在想事情
const restX = mood === "oops" ? -14 : 0, restY = mood === "oops" ? -12 : 0;
// 犯困眯眼：1 = 睁开，犯困 0.45（与被拽到最远时眯得一样紧）
let lid = 1, lidTarget = 1;
// 开心：0 = 圆眼，0.5 = 横线，1 = ^ ^
let joy = 0, joyTarget = 0;
// 生气：0..1
let anger = 0, angerTarget = 0;
// 晕：0..1
let dizzy = 0, dizzyTarget = 0;
// 歪头（出错页）：0..1，进页面后慢慢歪过去
let tilt = 0;
const tiltTarget = mood === "oops" ? 1 : 0;
// 正在进行的眨眼 / 单眼眨 / 跳的开始时间；null = 没有
let blinkAt = null, winkAt = null, jumpAt = null;
let running = false, last = 0;

/** 有东西要动时叫醒逐帧循环。 */
function kick() {
  if (running) return;
  running = true;
  last = performance.now();
  requestAnimationFrame(frame);
}

// ── 视线 ──
// lock：聚焦的输入框，盯着它看、不跟鼠标
let lock = null;
let pointerX = null, pointerY = null;   // 最近一次鼠标位置，解除 lock 后看回去

/** 朝屏幕坐标 (cx, cy) 看。离图标中心 500px 外看到头。 */
function lookAt(cx, cy) {
  const r = host.getBoundingClientRect();
  const dx = cx - (r.left + r.width / 2), dy = cy - (r.top + r.height / 2);
  const d = Math.hypot(dx, dy) || 1;
  const k = Math.min(d / 500, 1) * 16;
  // 两眼本来就偏右（右眼外沿离右边只剩 14），往右最多挪 4、往左 24，上下各 16，永远不出框
  tx = Math.max(-24, Math.min(4, dx / d * k * 1.5));
  ty = Math.max(-16, Math.min(16, dy / d * k));
  kick();
}
/** 按 lock 或鼠标位置重新定视线；都没有就回静止位。 */
function relook() {
  if (lock) {
    const r = lock.getBoundingClientRect();
    lookAt(r.left + r.width / 2, r.top + r.height / 2);
  } else if (pointerX !== null) lookAt(pointerX, pointerY);
  else { tx = restX; ty = restY; kick(); }
}

// ── 身体轮廓 ──
// 圆角方块（边长 192、圆角 46）沿周长等距采样 OUTLINE_N 个点。拖拽时每个点按离抓取点的远近
// 跟着挪（高斯衰减），近处被拉出去、远处基本不动，看起来是一块软糖被揪住一角。
const OUTLINE_N = 160, CORNER = 46;
const outline = (() => {
  const side = 192 - 2 * CORNER, arc = Math.PI * CORNER / 2;
  const total = 4 * (side + arc);
  const corner = (cx, cy, t) => [cx + CORNER * Math.cos(t), cy + CORNER * Math.sin(t)];
  // 从上边左端开始顺时针：上边、右上角、右边、右下角、下边、左下角、左边、左上角
  const segs = [
    [side, s => [CORNER + s, 0]],
    [arc, s => corner(192 - CORNER, CORNER, -Math.PI / 2 + s / CORNER)],
    [side, s => [192, CORNER + s]],
    [arc, s => corner(192 - CORNER, 192 - CORNER, s / CORNER)],
    [side, s => [192 - CORNER - s, 192]],
    [arc, s => corner(CORNER, 192 - CORNER, Math.PI / 2 + s / CORNER)],
    [side, s => [0, 192 - CORNER - s]],
    [arc, s => corner(CORNER, CORNER, Math.PI + s / CORNER)],
  ];
  const pts = [];
  for (let i = 0; i < OUTLINE_N; i++) {
    let s = total * i / OUTLINE_N;
    for (const [len, at] of segs) {
      if (s <= len) { pts.push(at(s)); break; }
      s -= len;
    }
  }
  return pts;
})();

/** 位移从抓取点 (gx, gy) 传到点 (px, py) 的比例：抓取点处是 1，离 75 单位约剩 0.6。 */
function pull(px, py, gx, gy) {
  return Math.exp(-((px - gx) ** 2 + (py - gy) ** 2) / (2 * 75 * 75));
}

/** 按拖拽位移生成身体 path：相邻两点的中点连成二次贝塞尔，原采样点当控制点，轮廓光滑。 */
function bodyPath(dx, dy, gx, gy) {
  const p = outline.map(([px, py]) => {
    const w = pull(px, py, gx, gy);
    return [px + dx * w, py + dy * w];
  });
  const mid = i => {
    const a = p[i % OUTLINE_N], b = p[(i + 1) % OUTLINE_N];
    return ((a[0] + b[0]) / 2).toFixed(2) + " " + ((a[1] + b[1]) / 2).toFixed(2);
  };
  let d = "M" + mid(0);
  for (let i = 1; i <= OUTLINE_N; i++) {
    const c = p[i % OUTLINE_N];
    d += "Q" + c[0].toFixed(2) + " " + c[1].toFixed(2) + " " + mid(i);
  }
  return d + "Z";
}

// ── 拖拽变形 ──
// 按住拖：被抓的地方跟着手走，越拉越费劲（橡皮筋，上限 STRETCH）；松手按欠阻尼弹簧弹回，晃几下停。
// 按下后没怎么动（4 单位以内）就松手算点击：跳一下。
const STRETCH = 70;
// 抓取点（192 画布坐标）、当前位移 D、速度 V（画布单位 / 秒）
let gx = 96, gy = 96, Dx = 0, Dy = 0, Vx = 0, Vy = 0;
let drag = null;   // 按住中：{ id, sx, sy, scale, moved }
host.addEventListener("pointerdown", e => {
  if (still || dizzy > 0.3) return;
  host.setPointerCapture(e.pointerId);
  host.classList.add("grabbing");
  const r = host.getBoundingClientRect();
  gx = (e.clientX - r.left) * 192 / r.width;
  gy = (e.clientY - r.top) * 192 / r.height;
  drag = { id: e.pointerId, sx: e.clientX, sy: e.clientY, scale: 192 / r.width, moved: false };
  Vx = Vy = 0;
  kick();
});
host.addEventListener("pointermove", e => {
  if (!drag || e.pointerId !== drag.id) return;
  // 松手事件丢了（在窗口外松开、触控板拖拽手势、系统弹窗抢焦点等）：鼠标早已没按着，按松手处理
  if (e.pointerType === "mouse" && e.buttons === 0) { release(e); return; }
  const rx = (e.clientX - drag.sx) * drag.scale, ry = (e.clientY - drag.sy) * drag.scale;
  const r = Math.hypot(rx, ry);
  if (r > 4) drag.moved = true;
  // 橡皮筋：实际位移 = S * (1 - e^(-r/S))，起手跟手，越远越拉不动。
  // 生气时 S 从 70 缩到 12：绷着劲不让你拽，只能扯动一点点，同时一直挣扎发抖
  const S = STRETCH * (1 - 0.83 * anger);
  const k = r ? S * (1 - Math.exp(-r / S)) / r : 0;
  Dx = rx * k; Dy = ry * k;
  if (anger > 0.5) shakeAt = performance.now();
  kick();
});
function release(e) {
  if (!drag || e.pointerId !== drag.id) return;
  const moved = drag.moved;
  drag = null;
  host.classList.remove("grabbing");
  poke(moved ? "drag" : "click");
  kick();
}
host.addEventListener("pointerup", release);
host.addEventListener("pointercancel", release);
// 捕获被浏览器收走时一定会触发，兜住 pointerup / pointercancel 没送到的情况
host.addEventListener("lostpointercapture", release);
// 切走窗口（Cmd+Tab 等）时手已经不在页面上了，直接弹回
addEventListener("blur", () => { if (drag) release({ pointerId: drag.id }); });

// ── 跳 ──
// 蓄力压扁（SQUASH）→ 抛物线腾空（按速度拉长）→ 落地按阻尼弹簧回弹（SETTLE）。
// 腾空高度随图标大小走（小图标跳得也矮）。
const SQUASH = 90, AIR = 380, SETTLE = 650;
const easeOut = p => 1 - (1 - p) * (1 - p);
function jumpPose(t) {
  if (t < SQUASH) {
    const p = easeOut(t / SQUASH);
    return { jy: 0, sx: 1 + 0.12 * p, sy: 1 - 0.16 * p, look: 5 * p };
  }
  t -= SQUASH;
  if (t < AIR) {
    const p = t / AIR;
    const h = host.offsetHeight * 0.19;
    const v = 1 - 2 * p;              // 归一化速度：起跳 1，最高点 0，落地前 -1
    const st = 0.1 * Math.abs(v);     // 越快拉得越长
    const k = Math.min(t / 60, 1);    // 起跳后 60ms 从压扁过渡到拉长，不在一帧里突变
    return {
      jy: -4 * h * p * (1 - p),
      sx: 1.12 * (1 - k) + (1 - 0.7 * st) * k,
      sy: 0.84 * (1 - k) + (1 + st) * k,
      look: -8 * v,                   // 往上冲眼睛往上看，往下掉往下看
    };
  }
  t -= AIR;
  if (t > SETTLE) return null;
  // 落地：衰减余弦，像果冻晃两下停住
  const d = 0.15 * Math.exp(-t / 110) * Math.cos(2 * Math.PI * t / 240);
  return { jy: 0, sx: 1 + 0.8 * d, sy: 1 - d, look: 30 * d };
}
/** 跳一下；还在空中时不重来（否则会瞬移回地面），落地回弹阶段可以接着跳。 */
function jump() {
  if (still) return;
  const now = performance.now();
  if (jumpAt !== null && now - jumpAt < SQUASH + AIR) return;
  jumpAt = now;
  kick();
}

// ── 眨眼：180ms 一闭一睁；单眼眨（wink）只闭右眼，时长 320ms，闭住停一下更像故意的 ──
const BLINK = 180, WINK = 320;
function blink() { blinkAt = performance.now(); kick(); }
function wink() { winkAt = performance.now(); kick(); }
// 每 2.5~6 秒随机眨一次，五分之一的概率连眨两下；邀请页四成概率换成单眼眨。
// 开心、生气、晕、犯困时不眨
(function scheduleBlink() {
  setTimeout(() => {
    if (!document.hidden && joyTarget === 0 && joy < 0.01 && anger < 0.01 && dizzy < 0.01 && lidTarget === 1) {
      if (mood === "wink" && Math.random() < 0.4) wink();
      else {
        blink();
        if (Math.random() < 0.2) setTimeout(blink, BLINK + 90);
      }
    }
    scheduleBlink();
  }, 2500 + Math.random() * 3500);
})();

// ── 犯困 ──
// 白天 12 秒没动静，眼皮慢慢耷拉；一动就眨一下醒过来。
// 深夜（本地 0~6 点）一打开就是困的，标题也带上 zZ；叫醒后 4 秒没动静又困回去。
const hour = new Date().getHours();
const night = hour < 6;
const TITLE = document.title;
let idleTimer = 0;
function doze() {
  lidTarget = 0.45;
  tx = restX; ty = 6;
  if (night) document.title = "zZ " + TITLE;
  kick();
}
/** 有动静：困着就醒，重新计时。 */
function awake() {
  if (lidTarget < 1) { lidTarget = 1; blink(); }
  if (night && !document.hidden) document.title = TITLE;
  clearTimeout(idleTimer);
  idleTimer = setTimeout(doze, night ? 4000 : 12000);
}

// ── 生气：一直招惹会生气 ──
// 3 秒内招惹分数满 6：点 1 分，拽 1.5 分。
// 生气时眉头压下来、身体涨红鼓起、气得发抖；点它不跳，拽它只扯动一点、抖得更凶。
// 停手 2.5 秒后慢慢消气，眨一下眼恢复。
let shakeAt = -1e9;   // 最近一次「被招惹到发抖」的时间
let pokes = [];       // 最近 3 秒内的招惹：{ t, w }
let calmTimer = 0;
/** 被招惹一次；kind = "click" | "drag"。没生气时点一下会跳，拽完不跳（已经在弹回了）。 */
function poke(kind) {
  const now = performance.now();
  pokes = pokes.filter(p => now - p.t < 3000);
  pokes.push({ t: now, w: kind === "drag" ? 1.5 : 1 });
  const score = pokes.reduce((sum, p) => sum + p.w, 0);
  if (angerTarget === 1 || score >= 6) {
    angerTarget = 1;
    joyTarget = 0;
    shakeAt = now;
    clearTimeout(calmTimer);
    calmTimer = setTimeout(() => { angerTarget = 0; pokes = []; kick(); setTimeout(blink, 450); }, 2500);
    kick();
  } else if (kind === "click") {
    jump();
  }
}
const BODY = [0xEA, 0x54, 0x38], MAD = [0xC9, 0x23, 0x16];
function bodyColor(t) {
  return "rgb(" + BODY.map((c, i) => Math.round(c + (MAD[i] - c) * t)).join(",") + ")";
}

// ── 开心：眼睛变 ^ ^ 并跳一下，1.2 秒后变回圆眼 ──
let happyTimer = 0;
function cheer() {
  if (angerTarget === 1 || dizzyTarget === 1) return;   // 气头上 / 晕着不理你
  awake();
  joyTarget = 1;
  jump();
  kick();
  clearTimeout(happyTimer);
  // 成功页本来就是笑着的，笑完不收
  happyTimer = setTimeout(() => { joyTarget = mood === "happy" ? 1 : 0; kick(); }, 1200);
}

// ── 晕：在它附近来回猛晃鼠标 ──
// 只算离图标中心 2.5 个身长以内的移动。水平方向每次掉头（且这一段走了 25px 以上）记一次，
// 1.2 秒内掉头 6 次就晕：两颗眼珠缩小一圈、各自绕小圈打转（左右反向），头顶三颗星星绕圈，
// 身体左右摇晃；2.6 秒后缓过来、眨眨眼。
let swing = { dir: 0, run: 0, flips: [] };
let dizzyTimer = 0;
function trackShake(e) {
  if (dizzyTarget === 1 || drag) return;
  const r = host.getBoundingClientRect();
  const near = Math.hypot(e.clientX - (r.left + r.width / 2), e.clientY - (r.top + r.height / 2)) < r.width * 2.5;
  if (!near || e.movementX === 0) return;
  const dir = Math.sign(e.movementX);
  if (dir === swing.dir) { swing.run += Math.abs(e.movementX); return; }
  const now = performance.now();
  if (swing.run > 25) swing.flips.push(now);
  swing = { dir, run: Math.abs(e.movementX), flips: swing.flips.filter(t => now - t < 1200) };
  if (swing.flips.length >= 6) {
    swing.flips = [];
    dizzyTarget = 1;
    joyTarget = 0;
    clearTimeout(dizzyTimer);
    dizzyTimer = setTimeout(() => { dizzyTarget = 0; kick(); setTimeout(blink, 500); setTimeout(blink, 800); }, 2600);
    kick();
  }
}
/** ^ 形眼睛：bend = 0 是一道横线（与压扁的圆眼重合），bend = 1 是完整的圆润拱形；宽 48，拱高 22。 */
function arcPath(cx, bend) {
  const yEnd = 106 + 8 * bend, yCtl = 106 - 30 * bend;
  return "M" + (cx - 24) + " " + yEnd.toFixed(2) +
    "C" + (cx - 18) + " " + yCtl.toFixed(2) + " " + (cx + 18) + " " + yCtl.toFixed(2) + " " + (cx + 24) + " " + yEnd.toFixed(2);
}
const smooth = t => t * t * (3 - 2 * t);
/** 指数平滑一步：cur 向 target 靠拢，时间常数 tau 毫秒；返回 [新值, 是否还在动]。 */
function approach(cur, target, dt, tau) {
  const v = cur + (target - cur) * (1 - Math.exp(-dt / tau));
  return Math.abs(target - v) > 0.003 ? [v, true] : [target, false];
}
const EYE_CX = [67.5, 147];

/** 每帧：视线、眼皮、开心、生气、晕、歪头、拖拽、眨眼、跳。全部按 dt（真实毫秒）算，不依赖帧率。 */
function frame(now) {
  // 首帧的 now 可能早于 kick() 记下的 last，dt 夹到 0 以上
  const dt = Math.max(0, Math.min(now - last, 50));
  last = now;
  let busy = false, b;

  // 视线 80ms 追过去；眼皮 400ms 慢慢合；开心 90ms；生气涨 80ms、消 500ms；晕 150ms；歪头 600ms
  [x, b] = approach(x, tx, dt, 80); busy ||= b;
  [y, b] = approach(y, ty, dt, 80); busy ||= b;
  [lid, b] = approach(lid, lidTarget, dt, 400); busy ||= b;
  [joy, b] = approach(joy, joyTarget, dt, 90); busy ||= b;
  [anger, b] = approach(anger, angerTarget, dt, angerTarget > anger ? 80 : 500); busy ||= b;
  [dizzy, b] = approach(dizzy, dizzyTarget, dt, 150); busy ||= b;
  [tilt, b] = approach(tilt, tiltTarget, dt, 600); busy ||= b;
  // 持续动着的状态：生气发抖、晕着转圈、按住
  if (anger > 0 || dizzy > 0 || drag) busy = true;

  // 拖拽：拖着时位移由手决定；松手后弹簧回弹（刚度 320、阻尼 13，欠阻尼晃 2~3 下）
  if (!drag) {
    if (Math.abs(Dx) + Math.abs(Dy) + (Math.abs(Vx) + Math.abs(Vy)) * 0.02 > 0.05) {
      const s = dt / 1000;
      Vx += (-320 * Dx - 13 * Vx) * s; Vy += (-320 * Dy - 13 * Vy) * s;
      Dx += Vx * s; Dy += Vy * s;
      busy = true;
    } else { Dx = Dy = Vx = Vy = 0; }
  }

  // 每只眼睛的睁开程度（1 = 全睁）
  // 被拽得越远眯得越紧（最多眯到 45%，生气时不眯、瞪着）；犯困用同一种眯眼，两者取更紧的
  const squint = Math.min(lid, 1 - 0.55 * (1 - anger) * Math.min(Math.hypot(Dx, Dy) / STRETCH, 1));
  const open = [squint, squint];
  if (blinkAt !== null) {
    // rAF 给的帧时间可能比 blink() 记下的时间早一点，负数按 0 算，否则眼睛会先变大
    const t = Math.max(0, now - blinkAt);
    if (t < BLINK) { const k = 1 - 0.84 * Math.sin(Math.PI * t / BLINK); open[0] *= k; open[1] *= k; busy = true; }
    else blinkAt = null;
  }
  if (winkAt !== null) {
    // 单眼眨：右眼 80ms 闭上、停 120ms、120ms 睁开
    const t = Math.max(0, now - winkAt);
    if (t < WINK) {
      const k = t < 80 ? t / 80 : t < 200 ? 1 : 1 - (t - 200) / 120;
      open[1] *= 1 - 0.84 * smooth(k);
      busy = true;
    } else winkAt = null;
  }

  // 身体姿势
  let jy = 0, sx = 1, sy = 1, look = 0;
  if (jumpAt !== null) {
    const pose = jumpPose(now - jumpAt);
    if (pose) { ({ jy, sx, sy, look } = pose); busy = true; }
    else jumpAt = null;
  }
  // 生气发抖：一直小幅颤（气鼓鼓），每被招惹一下来一阵 350ms 的大幅抖动；身体微微鼓起
  const burst = Math.max(0, 1 - (now - shakeAt) / 350);
  const jx = anger * Math.sin(now * 0.09) * (1.2 + 9 * burst);
  const puff = 1 + 0.035 * anger;
  // 晕：左右摇晃；出错页：歪头 8 度
  const rot = dizzy * 7 * Math.sin(now * 0.006) - 8 * tilt;
  host.style.transform = "translate3d(" + jx.toFixed(2) + "px," + jy.toFixed(2) + "px,0) rotate(" + rot.toFixed(2) + "deg) scale(" + (sx * puff).toFixed(4) + "," + (sy * puff).toFixed(4) + ")";

  const color = bodyColor(anger);
  body.setAttribute("d", bodyPath(Dx, Dy, gx, gy));
  body.setAttribute("fill", color);
  // 眉压：anger = 0 时在眼睛上方看不见（并隐藏，防拖拽时露出来）；anger = 1 时内侧角压到 y 108、外侧 y 78
  const inner = 62 + 46 * anger, outer = 62 + 16 * anger;
  brows[0].setAttribute("points", "28 40 106 40 106 " + inner.toFixed(2) + " 28 " + outer.toFixed(2));
  brows[1].setAttribute("points", "108 40 186 40 186 " + outer.toFixed(2) + " 108 " + inner.toFixed(2));
  for (const br of brows) {
    br.setAttribute("fill", color);
    br.setAttribute("display", anger > 0.001 ? "inline" : "none");
  }
  // 眼睛跟着身体被拽：按两眼中心（约 107, 101）处的拉动比例一起挪
  const ew = pull(107, 101, gx, gy);
  // 晕的时候不跟鼠标：视线权重随 dizzy 减到 0，改由下面的打转接管
  const gaze = 1 - dizzy;
  eyes.setAttribute("transform", "translate(" + (x * gaze + Dx * ew).toFixed(2) + " " + (y * gaze + look + Dy * ew).toFixed(2) + ")");

  // 晕：眼珠缩到 78%，各绕半径 10 的小圈转（约 0.6 秒一圈，左右反向，像天旋地转）
  const spin = now * 0.0105;
  const orbit = 10 * dizzy;
  const dz = 1 - 0.22 * dizzy;
  // 开心前半段（0 → 0.5）圆眼压成横线，后半段（0.5 → 1）横线弯成 ^，交接处形状重合
  const squash = smooth(Math.min(joy / 0.5, 1));
  const bend = smooth(Math.max((joy - 0.5) / 0.5, 0));
  const happy = joy > 0.5 && dizzy < 0.01;
  openEyes.setAttribute("display", happy ? "none" : "inline");
  happyEyes.setAttribute("display", happy ? "inline" : "none");
  if (happy) {
    arcs.forEach((a, i) => a.setAttribute("d", arcPath(EYE_CX[i], bend)));
  } else {
    // 胶囊眼：宽 w、高 h，圆角取短边一半；合眼往下眼睑方向（中心下移），像上眼皮落下来
    eyeEls.forEach((e, i) => {
      const dir = i ? -1 : 1;
      const ox = orbit * Math.cos(dir * spin), oy = orbit * Math.sin(dir * spin);
      const full = (62 - 47 * squash) * dz;
      const h = full * open[i];
      const w = 62 * dz;
      e.setAttribute("width", w.toFixed(2));
      e.setAttribute("x", (EYE_CX[i] + ox - w / 2).toFixed(2));
      e.setAttribute("height", h.toFixed(2));
      e.setAttribute("y", (101 + oy + 5 * squash - h / 2 + (full - h) * 0.2).toFixed(2));
      e.setAttribute("rx", (Math.min(w, h) / 2).toFixed(2));
    });
  }

  // 头顶星星：三颗在头顶（中心 96, -6）绕扁椭圆转，约 1.2 秒一圈。
  // 转到前面（sin > 0）时大而亮、画在身体前，转到后面时小而淡，有远近感；晕进来时从 0 放大出现
  if (dizzy > 0.01) {
    starsG.style.display = "inline";
    stars.forEach((st, i) => {
      const a = now * 0.0052 + i * 2 * Math.PI / 3;
      const depth = (Math.sin(a) + 1) / 2;   // 0 后 .. 1 前
      const k = dizzy * (0.65 + 0.45 * depth);
      st.setAttribute("transform", "translate(" + (96 + 62 * Math.cos(a)).toFixed(2) + " " + (-6 + 12 * Math.sin(a)).toFixed(2) + ") rotate(" + (a * 57.3 * 0.6).toFixed(1) + ") scale(" + k.toFixed(3) + ")");
      st.setAttribute("opacity", (0.45 + 0.55 * depth).toFixed(2));
    });
  } else starsG.style.display = "none";

  if (busy) requestAnimationFrame(frame);
  else running = false;
}

// ── 接线 ──
if (!still) {
  addEventListener("pointermove", e => {
    pointerX = e.clientX; pointerY = e.clientY;
    awake();
    trackShake(e);
    if (!lock) lookAt(e.clientX, e.clientY);
  });
  addEventListener("pointerdown", e => {
    pointerX = e.clientX; pointerY = e.clientY;
    awake();
    if (!lock) lookAt(e.clientX, e.clientY);
  });
  // 鼠标离开窗口：回静止位
  document.addEventListener("pointerleave", () => { pointerX = pointerY = null; relook(); });
  // 打字也算有动静
  addEventListener("keydown", awake);

  // 输入框聚焦时看着输入框
  document.addEventListener("focusin", e => {
    if (e.target.matches("input, textarea")) { lock = e.target; relook(); }
  });
  document.addEventListener("focusout", e => {
    if (lock === e.target) { lock = null; relook(); }
  });
}

// 点下载：开心一下
for (const el of document.querySelectorAll("[data-nion-download]")) el.addEventListener("click", cheer);

// 切走标签页：标题变成在等你；切回来眨一下眼
document.addEventListener("visibilitychange", () => {
  if (document.hidden) { document.title = "(•  •) Nion 在等你"; return; }
  document.title = TITLE;
  if (!still) { awake(); blink(); }
});

// 打开开发者工具的人能看到的小招呼
console.log("%c ●  ● %c 嗨，翻到这里了？Nion 是开源的：https://github.com/Echoer009/Nion",
  "background:#EA5438;color:#FBF4E8;font-size:20px;border-radius:8px;padding:6px 10px", "color:inherit;font-size:13px");

// 开场
tx = restX; ty = restY;
if (still) {
  // 不动的版本：只画一帧
} else if (night) {
  doze();
} else {
  awake();
  // 成功页：一直笑着，不跳
  if (mood === "happy") joyTarget = 1;
  if (mood === "wink") setTimeout(wink, 600);
}
kick();

window.NionMascot = { cheer };
})();
