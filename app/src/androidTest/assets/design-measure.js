// Замер экрана для дизайнера (T7, D96): DesignTest выполняет это на странице (evaluateJavascript) — сайт в WebView приложения.
// Правила — из design/specs сайта:
//   MOVIL-REPASO.md — текста меньше 12 px нет (кроме логотипов), размеров шрифта на странице не больше 7, начертаний
//                     500 и 900 нет, обрезанного текста нет, боковой отступ 16 px;
//   ESPACIO.md §7, MOVIL-COMPACTO.md §12 (D60) — нажимаемое от 44 px;
//   ESPACIO.md — закреплённое (шапка, полосы, меню) на телефоне не больше 40 % первого экрана и 18 % после прокрутки.
// Вердикт дизайнера design/reviews/android-2026-11-25.md: зона касания — с ::before/::after (отрицательный inset) и со
// строкой-<label> вокруг галочки; ряд с прокруткой зону режет; исключения §1.3 (ⓘ и ссылка в строке текста, день в графике
// недели, точки находок) — отдельно, не замечание; обрезанные имена товаров и рецептов в карточках и хвост адреса в шапке
// (§2) — допустимо, тоже отдельно. pointer — палец или мышь: в эмуляторе WebView бывает «мышь» (pointer: fine), и правила
// сайта @media (pointer: coarse) тогда не включаются — зоны на телефоне больше.
// Считается первые три экрана страницы. Возвращает числа и примеры — без оценок «хорошо/плохо» (их ставит report).
(function measure() {
  const W = innerWidth;
  const vh = innerHeight;
  const LIM = 3 * vh;
  const sy = scrollY;
  const fixedOf = (el) => {
    for (let e = el; e && e !== document.body && e !== document.documentElement; e = e.parentElement) {
      const p = getComputedStyle(e).position;
      if (p === 'fixed' || p === 'sticky') return e;
    }
    return null;
  };
  const visible = (el) => {
    const cs = getComputedStyle(el);
    if (cs.visibility === 'hidden' || cs.display === 'none' || Number(cs.opacity) === 0) return false;
    const r = el.getBoundingClientRect();
    return r.width > 0 && r.height > 0;
  };
  const label = (el) => {
    const cls = typeof el.className === 'string' && el.className.trim() ? '.' + el.className.trim().split(/\s+/).slice(0, 2).join('.') : '';
    const txt = (el.innerText || el.getAttribute('aria-label') || el.getAttribute('alt') || '').replace(/\s+/g, ' ').trim().slice(0, 24);
    return `${el.tagName.toLowerCase()}${el.id ? '#' + el.id : ''}${cls}${txt ? ` «${txt}»` : ''}`;
  };
  const isLogo = (el) => !!el.closest('[class*="logo"], [class*="Logo"]');
  const pointer = matchMedia('(pointer: coarse)').matches ? 'coarse' : matchMedia('(pointer: fine)').matches ? 'fine' : 'none';
  // Исключения §1.3: [селектор, почему]
  const EXEMPT = [
    ['.cat-how-btn', 'ⓘ в строке текста'],
    ['.deals-foot a', 'ссылка в абзаце'],
    ['button.b3-g', 'день в графике недели'],
    ['.hz-dots button', 'точки находок'],
  ];
  // Обрезка, которая допустима (§2): имена в карточках — полное имя на своей странице
  const CLIP_OK = '.pname, .hc-name, .rc-name, .nr-c';
  const pxv = (v) => (/^-?[\d.]+px$/.test(v) ? parseFloat(v) : null);
  const n1 = (v) => (Math.abs(v - Math.round(v)) < 0.05 ? String(Math.round(v)) : v.toFixed(1));
  // Зона касания: коробка, строка-<label> вокруг галочки, ::before/::after с отрицательным inset; то, что выходит за
  // коробку, режут предки с overflow (ряд с прокруткой), саму коробку — нет
  const zoneOf = (el) => {
    const r = el.getBoundingClientRect();
    let z = { l: r.left, t: r.top, r: r.right, b: r.bottom };
    const grow = (x) => {
      z = { l: Math.min(z.l, x.l), t: Math.min(z.t, x.t), r: Math.max(z.r, x.r), b: Math.max(z.b, x.b) };
    };
    if (el.tagName === 'INPUT' && /^(checkbox|radio)$/.test(el.type)) {
      const lab = el.closest('label');
      if (lab) {
        const lr = lab.getBoundingClientRect();
        grow({ l: lr.left, t: lr.top, r: lr.right, b: lr.bottom });
      }
    }
    if (getComputedStyle(el).position !== 'static') {
      for (const pe of ['::before', '::after']) {
        const ps = getComputedStyle(el, pe);
        if (!ps.content || ps.content === 'none' || ps.content === 'normal' || ps.display === 'none') continue;
        if (ps.position !== 'absolute' || ps.pointerEvents === 'none') continue;
        const t = pxv(ps.top), l = pxv(ps.left), rr = pxv(ps.right), bb = pxv(ps.bottom);
        if (t === null || l === null || rr === null || bb === null) continue;
        grow({ l: r.left + l, t: r.top + t, r: r.right - rr, b: r.bottom - bb });
      }
    }
    for (let a = el.parentElement; a && a !== document.body && a !== document.documentElement; a = a.parentElement) {
      const cs = getComputedStyle(a);
      if (cs.overflowX === 'visible' && cs.overflowY === 'visible') continue;
      const ar = a.getBoundingClientRect();
      if (cs.overflowX !== 'visible') z = { ...z, l: Math.max(z.l, Math.min(ar.left, r.left)), r: Math.min(z.r, Math.max(ar.right, r.right)) };
      if (cs.overflowY !== 'visible') z = { ...z, t: Math.max(z.t, Math.min(ar.top, r.top)), b: Math.min(z.b, Math.max(ar.bottom, r.bottom)) };
    }
    return { w: z.r - z.l, h: z.b - z.t };
  };
  const ctx2d = document.createElement('canvas').getContext('2d');
  // Адрес в шапке: обрезан хвост — допустимо, не влезает первое слово («Belgrano…») — нет (§2)
  const firstWordFits = (el) => {
    const w = (el.textContent || '').trim().split(/\s+/)[0] || '';
    ctx2d.font = getComputedStyle(el).font;
    return ctx2d.measureText(w).width <= el.clientWidth + 1;
  };

  // Текст: размеры и начертания, мелкий текст, боковые отступы
  const sizes = {};
  const weights = {};
  const small = [];
  const heavy = [];
  let left = Infinity;
  let right = Infinity;
  const tw = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
  const rng = document.createRange();
  while (tw.nextNode()) {
    const t = tw.currentNode;
    const s = t.textContent.replace(/\s+/g, ' ').trim();
    if (!s || !/[\p{L}\p{N}]/u.test(s)) continue;
    const el = t.parentElement;
    if (!el || ['SCRIPT', 'STYLE', 'NOSCRIPT', 'TEMPLATE', 'OPTION'].includes(el.tagName) || !visible(el)) continue;
    rng.selectNodeContents(t);
    const rs = [...rng.getClientRects()].filter((r) => r.width > 0 && r.height > 0);
    if (!rs.length) continue;
    const top = rs[0].top + (fixedOf(el) ? 0 : sy);
    if (top > LIM) continue;
    const cs = getComputedStyle(el);
    const px = Math.round(parseFloat(cs.fontSize) * 10) / 10;
    sizes[px] = (sizes[px] || 0) + 1;
    weights[cs.fontWeight] = (weights[cs.fontWeight] || 0) + 1;
    if (px < 12 && !isLogo(el) && small.length < 10) small.push(`${s.slice(0, 26)} — ${px} px`);
    if ((cs.fontWeight === '500' || cs.fontWeight === '900') && heavy.length < 6) heavy.push(`${s.slice(0, 26)} — ${cs.fontWeight}`);
    // Отступ от края — только у текста в пределах экрана по ширине и не в карусели (её ряд уходит за край нарочно)
    const inRow = el.closest('.hscroll, [class*="scroll"], [class*="carousel"], [class*="row"]');
    for (const r of rs) {
      if (r.right <= 0 || r.left >= W || inRow) continue;
      left = Math.min(left, r.left);
      right = Math.min(right, W - r.right);
    }
  }

  // Нажимаемое меньше 44 px (ссылка внутри строки текста — не в счёт)
  const smallTargets = [];
  const exempt = [];
  let targets = 0;
  for (const el of document.querySelectorAll('a[href], button, [role="button"], input:not([type="hidden"]), select, textarea, summary, label[for]')) {
    if (!visible(el) || el.closest('[aria-hidden="true"], [inert]')) continue;
    const r = el.getBoundingClientRect();
    const top = r.top + (fixedOf(el) ? 0 : sy);
    // За краем экрана (ссылка «Ir al contenido» прячется выше верха, пока на неё не перейдут с клавиатуры) — не в счёт
    if (top > LIM || r.right <= 0 || r.left >= W || r.bottom + sy <= 0) continue;
    const cs = getComputedStyle(el);
    if (el.tagName === 'A' && cs.display === 'inline' && el.parentElement && el.parentElement.innerText.trim().length > el.innerText.trim().length + 3) continue;
    targets++;
    const z = zoneOf(el);
    if (z.h >= 43.95 && z.w >= 43.95) continue;
    const what = `${label(el)} ${n1(z.w)}×${n1(z.h)}`;
    const ex = EXEMPT.find(([sel]) => el.matches(sel));
    if (ex) {
      if (exempt.length < 8) exempt.push(`${what} — ${ex[1]}`);
    } else if (smallTargets.length < 12) smallTargets.push(what);
  }

  // Обрезанный текст: многоточие или line-clamp, а текст не влез
  const clipped = [];
  const clippedOk = [];
  for (const el of document.querySelectorAll('body *')) {
    const cs = getComputedStyle(el);
    const clamp = cs.webkitLineClamp && cs.webkitLineClamp !== 'none';
    if (cs.textOverflow !== 'ellipsis' && !clamp) continue;
    if (!visible(el)) continue;
    const r = el.getBoundingClientRect();
    if (r.top + sy > LIM) continue;
    if (el.scrollWidth > el.clientWidth + 1 || el.scrollHeight > el.clientHeight + 1) {
      if (el.matches(CLIP_OK)) {
        if (clippedOk.length < 6) clippedOk.push(label(el));
      } else if (el.matches('.hchip-b') && firstWordFits(el)) {
        if (clippedOk.length < 6) clippedOk.push(`${label(el)} — хвост адреса`);
      } else if (clipped.length < 10) {
        clipped.push(el.matches('.hchip-b') ? `${label(el)} — первое слово не влезает` : label(el));
      }
    }
  }

  // Закреплённое: сколько первого экрана занимают fixed и sticky (верхние, без вложенных)
  const fixedShare = () => {
    let h = 0;
    for (const el of document.querySelectorAll('body *')) {
      const p = getComputedStyle(el).position;
      if ((p !== 'fixed' && p !== 'sticky') || !visible(el) || fixedOf(el.parentElement)) continue;
      const r = el.getBoundingClientRect();
      const a = Math.max(0, r.top);
      const b = Math.min(vh, r.bottom);
      if (b > a && r.width > W / 2) h += b - a;
    }
    return Math.round((100 * h) / vh);
  };

  return {
    width: W,
    height: vh,
    pointer,
    sideScroll: Math.max(0, document.documentElement.scrollWidth - W),
    screens: Math.round((document.documentElement.scrollHeight / vh) * 10) / 10,
    sizes: Object.keys(sizes).map(Number).sort((a, b) => a - b),
    weights: Object.keys(weights).sort(),
    small,
    heavy,
    targets,
    smallTargets,
    exempt,
    clipped,
    clippedOk,
    left: left === Infinity ? null : Math.round(left),
    right: right === Infinity ? null : Math.round(right),
    fixedTop: fixedShare(),
  };
})();
