"""Снимки и замер для дизайнера в Chromium с экраном телефона и касанием (T7, D96) — рядом с DesignTest на эмуляторе.

Зачем: в эмуляторе WebView бывает «мышь» (pointer: fine), и правила сайта для пальца (@media (pointer: coarse)) там не
включаются — DesignTest видит зоны касания меньше, чем на телефоне. Здесь — касание (pointer: coarse), как у человека,
тот же замер (app/src/androidTest/assets/design-measure.js), те же 12 экранов и состояние, что в DesignTest.kt.
Вывод — строки «INSTRUMENTATION_STATUS: design=<JSON>», как у DesignTest: их собирает tools/ci/design/report.js.

  python tools/ci/design/chromium.py <адрес демо-сервера> <папка> <ширина dp> > design-chromium-412.txt
"""
import json
import os
import sys
import time

from playwright.sync_api import sync_playwright

BASE = sys.argv[1].rstrip('/')
OUT = sys.argv[2]
WIDTH = int(sys.argv[3]) if len(sys.argv) > 3 else 412
HERE = os.path.dirname(os.path.abspath(__file__))
MEASURE = open(os.path.join(HERE, '..', '..', '..', 'app', 'src', 'androidTest', 'assets', 'design-measure.js'), encoding='utf-8').read()

# Как DesignTest.kt: адрес приёмки QA, испанский, без листа оплаты, корзина — по 3 товара yerba и leche
LOC = {'lat': -34.553492488, 'lng': -58.453999699, 'label': 'Franklin D. Roosevelt 1700, Belgrano, Ciudad Autónoma de Buenos Aires', 'kind': 'address'}
SCREENS = [
    ('inicio', '/', 'Главная'), ('ofertas-coto', '/ofertas/coto', 'Скидки сети'), ('catalogo', '/catalogo', 'Каталог'),
    ('catalogo-yerba', '/catalogo/yerba', 'Раздел каталога'), ('buscar-leche', '/buscar?q=leche', 'Поиск «leche»'),
    ('producto-banana', '/p/banana', 'Товар'), ('recetas', '/recetas', 'Рецепты'), ('receta', '/recetas/milanesas-con-pure', 'Рецепт'),
    ('descuentos', '/descuentos', 'Скидки дня'), ('ahorro', '/ahorro', '«Mi ahorro»'), ('pagos', '/cuenta/pagos', 'Способы оплаты'),
    ('canasta', '/canasta', 'Корзина и ответ'),
]
SETTLED = ("(function(){var n=document.querySelectorAll('[class*=\"skel\"],[aria-busy=\"true\"]');"
           "for(var i=0;i<n.length;i++){var r=n[i].getBoundingClientRect();"
           "if(r.width>0&&r.height>0&&r.bottom>0&&r.top<innerHeight)return false;}return true;})()")
FIXED_AFTER = ("(function(){var h=0,a=document.querySelectorAll('body *');for(var i=0;i<a.length;i++){var cs=getComputedStyle(a[i]);"
               "if(cs.position!=='fixed'&&cs.position!=='sticky')continue;var r=a[i].getBoundingClientRect();"
               "if(r.width<innerWidth/2||cs.visibility==='hidden'||cs.display==='none')continue;"
               "var t=Math.max(0,r.top),b=Math.min(innerHeight,r.bottom);if(b>t)h+=b-t;}return Math.round(100*h/innerHeight)})()")
# Сайт в приложении: мост с info() — как MainActivity (без него сайт показывает баннер «Instalá la app»)
BRIDGE = ("window.CanastaApp={info:function(){return JSON.stringify({platform:'android',version:'ci',push:'off',fontScale:1})},"
          "haptic:function(){}};")
UA = ('Mozilla/5.0 (Linux; Android 14; Pixel 6; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/140.0.0.0 '
      'Mobile Safari/537.36 CanastaCercaAndroid/ci')
# Экран 1080 × 2400, как у эмулятора: 412 dp — плотность 2,625, 360 dp — 3; сверху строка состояния, снизу панель
SIZE = {412: (412, 915 - 24 - 48, 2.625), 360: (360, 800 - 24 - 48, 3)}

os.makedirs(OUT, exist_ok=True)
w, h, dpr = SIZE.get(WIDTH, (WIDTH, 800, 3))
with sync_playwright() as p:
    b = p.chromium.launch()
    c = b.new_context(viewport={'width': w, 'height': h}, device_scale_factor=dpr, is_mobile=True, has_touch=True,
                      user_agent=UA, service_workers='block', locale='es-AR')
    c.add_init_script(BRIDGE)
    pg = c.new_page()
    cdp = c.new_cdp_session(pg)
    cdp.send('Emulation.setTouchEmulationEnabled', {'enabled': True, 'maxTouchPoints': 5})
    pg.goto(BASE + '/', wait_until='domcontentloaded')
    basket = []
    for cat in ('yerba', 'leche'):
        items = pg.evaluate("c => fetch('/api/catalog?cat=' + c).then(r => r.json()).then(j => j.items || [])", cat)
        for x in items[:3]:
            basket.append({'id': x.get('id'), 'name': x.get('name'), 'brand': x.get('brand'), 'presentation': x.get('presentation'),
                           'qty': 1, 'scope': 'super', 'prices': None, 'offers': {}, 'pays': {}})
    # Приветствие первого запуска (W428) человек уже закрыл — «Ahora no» (onbSkipAt), как в DesignTest.kt
    now = int(time.time() * 1000)
    state = {'loc': LOC, 'lang': 'es', 'radiusKm': 2, 'onboardPay': 'done', 'onbSkipAt': now, 'onbLocSkipAt': now, 'basket': basket}
    pg.evaluate("s => localStorage.setItem('canasta-cerca-v1', s)", json.dumps(state))
    for sid, path, what in SCREENS:
        out = {'id': sid, 'path': path, 'what': what, 'dp': str(WIDTH)}
        try:
            pg.goto(BASE + path, wait_until='load', timeout=40000)
            if sid == 'canasta':
                pg.evaluate("(function(){var b=document.querySelector('#calc-btn');if(b&&!b.disabled)b.click();})()")
                pg.wait_for_function("!!(document.querySelector('#results')||{}).innerText", timeout=25000)
            try:
                pg.wait_for_function(SETTLED, timeout=8000)
            except Exception:
                pass
            pg.wait_for_timeout(700)
            first, second = f'{WIDTH}-{sid}-1.png', f'{WIDTH}-{sid}-2.png'
            pg.screenshot(path=os.path.join(OUT, first))
            m = pg.evaluate(MEASURE)
            pg.evaluate('window.scrollTo(0, innerHeight * 0.9)')
            pg.wait_for_timeout(800)
            pg.screenshot(path=os.path.join(OUT, second))
            m['fixedAfter'] = pg.evaluate(FIXED_AFTER)
            out['m'] = m
            out['shots'] = [first, second]
        except Exception as e:
            out['error'] = str(e).splitlines()[0][:200]
        print('INSTRUMENTATION_STATUS: design=' + json.dumps(out, ensure_ascii=False), flush=True)
    b.close()
