// App 内嵌启动器：注入数据目录、切换工作目录，再动态加载 iptv 服务主程序。
//
// 本文件随 APK 单独打包，NodeRunner 每次启动都会覆盖写到代码目录的 bootstrap.mjs。
// 上游源码包里没有这个文件，只放在 iptv.zip 里的话，「检查内置服务更新」换完代码后
// 服务就再也起不来了。
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import * as nodeModule from 'node:module';

console.log('[bootstrap] start ' + process.version);
const argv = process.argv;
const i = argv.indexOf('--data-dir');
const dataDir = i > -1 && argv[i + 1] ? argv[i + 1] : '';
if (dataDir) {
  process.env.mdataDir = dataDir;
  process.env.DATA_DIR = dataDir;
}

// ===== App 内嵌场景的启动加速（电视/手机算力与网络都有限）=====
// 1. 关闭台标托管：跳过首次启动数百张台标图片的下载与校验，直接用源自带台标。
process.env.menableLogoCache = 'false';
// 2. 关闭外部 EPG 聚合：外部 XMLTV 源下载很慢且对电视观看非必需。
process.env.menableEpgAggregation = 'false';
// 3. 编译缓存：第二次启动起不必重新编译全部 JS。
try {
  if (dataDir && nodeModule.enableCompileCache) {
    nodeModule.enableCompileCache(join(dataDir, '.compile-cache'));
  }
} catch (e) { /* 只影响速度 */ }

// 4. 调整首轮抓取的调度。上游流程是「外部订阅 → 逐个模块 → 逐台节目单 → 写列表」全串行，
//    列表要等最慢的一步做完才出现，而 App 根本不用那份节目单。这里在加载时改写两处源码
//    （不改磁盘文件，服务升级后依然生效；上游改了写法就匹配不上，自动退回原流程）。
const MODULE_CONCURRENCY = 6;
const PUBLISH_INTERVAL_MS = 4000;

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

function hasPlaylist() {
  try {
    const file = join(dataDir || process.cwd(), 'interface.txt');
    return existsSync(file) && readFileSync(file, 'utf8').includes('group-title=');
  } catch (e) { return false; }
}

/** 外部订阅与抓取模块并行；抓取期间分批发布，全部抓完立刻发布一次，之后才轮到节目单。 */
globalThis.__yspStartup = async ({ fetchAll, publish }) => {
  // 已有上次的完整列表时不发布半成品，免得频道先变少再变多
  const progressive = !hasPlaylist();
  let done = false;
  globalThis.__yspWarming = true;
  const all = Promise.allSettled(fetchAll()).then(results => {
    done = true;
    for (const r of results) {
      if (r.status === 'rejected') console.error('[bootstrap] fetch failed: ' + r.reason);
    }
  });
  const safePublish = async () => {
    try { await publish(); } catch (e) { console.error('[bootstrap] publish failed: ' + e); }
  };
  try {
    while (!done) {
      await Promise.race([all, sleep(PUBLISH_INTERVAL_MS)]);
      if (!done && progressive) await safePublish();
    }
  } finally {
    globalThis.__yspWarming = false;
  }
  await safePublish();
  console.log('[bootstrap] first playlist published');
};

const PATCHES = [
  {
    file: '/utils/extractorManager.js',
    from: /const MODULE_CONCURRENCY = \d+/,
    to: 'const MODULE_CONCURRENCY = ' + MODULE_CONCURRENCY,
  },
  {
    // 首轮抓取还在跑时，发布列表不能反过来串行等待没抓到的模块
    file: '/utils/extractorManager.js',
    from: /async ensureWarm\(\) \{/,
    to: 'async ensureWarm() {\n    if (globalThis.__yspWarming) return { updated: false, results: [] }',
  },
  {
    file: '/utils/updateData.js',
    from: /await updateExternalSources\(\{ startupMode: true \}\)[\s\S]{0,600}?await updateExtractors\(\{ forceAll: true \}\)/,
    to: 'await globalThis.__yspStartup({'
      + ' fetchAll: () => [updateExternalSources({ startupMode: true }), updateExtractors({ forceAll: true })],'
      + ' publish: () => updateTV(hours, { regenerateOnly: true }) })',
  },
];
// 5. 内置的 Node 不带 ICU，Intl 整个不存在。只补上游用到的三样：
//    DisplayNames（utils/epgRegions.js 一加载就用，判断两位代码是不是国家/地区）、
//    DateTimeFormat（山西、新疆模块取北京时间的日期算签名）、Collator（后台的分组按名称排序）。
if (typeof Intl === 'undefined') {
  const regions = new Set(('AC AD AE AF AG AI AL AM AN AO AQ AR AS AT AU AW AX AZ BA BB BD BE BF BG BH BI BJ BL BM BN BO BQ BR '
    + 'BS BT BU BV BW BY BZ CA CC CD CF CG CH CI CK CL CM CN CO CP CQ CR CS CU CV CW CX CY CZ DD DE DG DJ '
    + 'DK DM DO DY DZ EA EC EE EG EH ER ES ET EU EZ FI FJ FK FM FO FR FX GA GB GD GE GF GG GH GI GL GM GN '
    + 'GP GQ GR GS GT GU GW GY HK HM HN HR HT HU HV IC ID IE IL IM IN IO IQ IR IS IT JE JM JO JP KE KG KH '
    + 'KI KM KN KP KR KW KY KZ LA LB LC LI LK LR LS LT LU LV LY MA MC MD ME MF MG MH MK ML MM MN MO MP MQ '
    + 'MR MS MT MU MV MW MX MY MZ NA NC NE NF NG NH NI NL NO NP NR NU NZ OM PA PE PF PG PH PK PL PM PN PR '
    + 'PS PT PW PY QA QO RE RH RO RS RU RW SA SB SC SD SE SG SH SI SJ SK SL SM SN SO SR SS ST SU SV SX SY '
    + 'SZ TA TC TD TF TG TH TJ TK TL TM TN TO TP TR TT TV TW TZ UA UG UK UM UN US UY UZ VA VC VD VE VG VI '
    + 'VN VU WF WS XA XB XK YD YE YT YU ZA ZM ZR ZW').split(' '));
  globalThis.Intl = {
    DisplayNames: class {
      of(code) { return regions.has(code) ? code : undefined; }
    },
    DateTimeFormat: class {
      constructor(locale, options = {}) {
        // 只认「北京时间的年月日」，别的用法照旧报错，免得悄悄给出错误结果
        const { timeZone, year, month, day, ...rest } = options;
        if (timeZone !== 'Asia/Shanghai' || year !== 'numeric' || month !== '2-digit' || day !== '2-digit'
            || Object.keys(rest).length) {
          throw new RangeError('Intl.DateTimeFormat: 内置环境不支持 ' + JSON.stringify(options));
        }
      }
      formatToParts(date = Date.now()) {
        const [year, month, day] = new Date(Number(date) + 8 * 3600e3).toISOString().slice(0, 10).split('-');
        return [{ type: 'year', value: year }, { type: 'month', value: month }, { type: 'day', value: day }];
      }
    },
    Collator: class {
      // 没有拼音表，汉字只能按编码排；数字按大小排（CCTV-2 在 CCTV-10 前面）
      compare(a, b) {
        const x = String(a).match(/\d+|\D+/g) || [], y = String(b).match(/\d+|\D+/g) || [];
        for (let i = 0; i < x.length && i < y.length; i++) {
          if (x[i] === y[i]) continue;
          const d = Number(x[i]) - Number(y[i]);
          if (d) return d;
          return x[i] < y[i] ? -1 : 1;
        }
        return x.length - y.length;
      }
    },
  };
}

// 6. 内置的 Node 不带 ICU，正则里写 \p{…} 直接是语法错误，整个服务都起不来（上游 5.34 起用到）。
//    加载时换成等价的字符区间。常用文字和标点是准的，冷门文字按整段放宽；区间都要配 u 标志，\p 本来就要。
const UNICODE_CLASSES = {
  L: 'A-Za-z\\u00aa\\u00b5\\u00ba\\u00c0-\\u00d6\\u00d8-\\u00f6\\u00f8-\\u02c1\\u0370-\\u0373\\u0376-\\u037d\\u037f'
    + '\\u0386\\u0388-\\u0481\\u048a-\\u1fff\\u2071\\u207f\\u2090-\\u209c\\u2c00-\\u2dff\\u3005\\u3006\\u3031-\\u3035'
    + '\\u303b\\u303c\\u3041-\\u3096\\u309d-\\u309f\\u30a1-\\u30fa\\u30fc-\\u318e\\u31a0-\\u31bf\\u31f0-\\u31ff'
    + '\\u3400-\\u4dbf\\u4e00-\\ua48c\\ua4d0-\\ud7ff\\uf900-\\ufd3d\\ufd50-\\ufdfb\\ufe70-\\ufefc\\uff21-\\uff3a'
    + '\\uff41-\\uff5a\\uff66-\\uffdc\\u{10000}-\\u{1cfff}\\u{20000}-\\u{3ffff}',
  N: '0-9\\u00b2\\u00b3\\u00b9\\u00bc-\\u00be\\u0660-\\u0669\\u06f0-\\u06f9\\u0966-\\u096f\\u0e50-\\u0e59\\u2070'
    + '\\u2074-\\u2079\\u2080-\\u2089\\u2150-\\u2189\\u2460-\\u249b\\u24ea-\\u24ff\\u2776-\\u2793\\u3007\\u3021-\\u3029'
    + '\\u3038-\\u303a\\u3192-\\u3195\\u3220-\\u3229\\u3248-\\u324f\\u3251-\\u325f\\u3280-\\u3289\\u32b1-\\u32bf'
    + '\\uff10-\\uff19',
  M: '\\u0300-\\u036f\\u0483-\\u0489\\u0591-\\u05bd\\u064b-\\u065f\\u0900-\\u0903\\u093a-\\u093c\\u093e-\\u094f'
    + '\\u0e31\\u0e34-\\u0e3a\\u0e47-\\u0e4e\\u1ab0-\\u1ace\\u1dc0-\\u1dff\\u20d0-\\u20f0\\u302a-\\u302f\\u3099\\u309a'
    + '\\ufe00-\\ufe0f\\ufe20-\\ufe2f\\u{e0100}-\\u{e01ef}',
  P: '\\u0021-\\u0023\\u0025-\\u002a\\u002c-\\u002f\\u003a\\u003b\\u003f\\u0040\\u005b-\\u005d\\u005f\\u007b\\u007d'
    + '\\u00a1\\u00a7\\u00ab\\u00b6\\u00b7\\u00bb\\u00bf\\u2010-\\u2027\\u2030-\\u2043\\u2045-\\u2051\\u2053-\\u205e'
    + '\\u207d\\u207e\\u208d\\u208e\\u2308-\\u230b\\u2329\\u232a\\u2768-\\u2775\\u27c5\\u27c6\\u27e6-\\u27ef'
    + '\\u2983-\\u2998\\u29d8-\\u29db\\u29fc\\u29fd\\u2e00-\\u2e2e\\u2e30-\\u2e4f\\u2e52-\\u2e5d\\u3001-\\u3003'
    + '\\u3008-\\u3011\\u3014-\\u301f\\u3030\\u303d\\u30a0\\u30fb\\ufe10-\\ufe19\\ufe30-\\ufe52\\ufe54-\\ufe61\\ufe63'
    + '\\ufe68\\ufe6a\\ufe6b\\uff01-\\uff03\\uff05-\\uff0a\\uff0c-\\uff0f\\uff1a\\uff1b\\uff1f\\uff20\\uff3b-\\uff3d'
    + '\\uff3f\\uff5b\\uff5d\\uff5f-\\uff65',
  'Script=Han': '\\u2e80-\\u2e99\\u2e9b-\\u2ef3\\u2f00-\\u2fd5\\u3005\\u3007\\u3021-\\u3029\\u3038-\\u303b'
    + '\\u3400-\\u4dbf\\u4e00-\\u9fff\\uf900-\\ufa6d\\ufa70-\\ufad9\\u{20000}-\\u{3ffff}',
};

/** 这个位置是否在正则的 […] 里面：从行首扫过来，跳过转义。 */
function inCharClass(source, at) {
  let inside = false;
  for (let i = source.lastIndexOf('\n', at - 1) + 1; i < at; i++) {
    if (source[i] === '\\') i++;
    else if (source[i] === '[') inside = true;
    else if (source[i] === ']') inside = false;
  }
  return inside;
}

function expandUnicodeClasses(source, url) {
  return source.replace(/(?<!\\)\\p\{([\w=]+)\}/g, (whole, name, at) => {
    const ranges = UNICODE_CLASSES[name];
    if (!ranges) {
      console.warn('[bootstrap] unsupported ' + whole + ' in ' + url);
      return whole;
    }
    return inCharClass(source, at) ? ranges : '[' + ranges + ']';
  });
}

try {
  nodeModule.registerHooks({
    load(url, context, nextLoad) {
      const result = nextLoad(url, context);
      if (url.includes('/node_modules/') || !url.startsWith('file:') || result.source == null) return result;
      const patches = PATCHES.filter(p => url.endsWith(p.file));
      let source = typeof result.source === 'string'
        ? result.source : new TextDecoder().decode(result.source);
      if (!patches.length && !source.includes('\\p{')) return result;
      source = expandUnicodeClasses(source, url);
      for (const p of patches) {
        if (p.from.test(source)) source = source.replace(p.from, () => p.to);
        else console.warn('[bootstrap] patch not applicable: ' + p.file);
      }
      return { ...result, source };
    },
  });
} catch (e) {
  console.warn('[bootstrap] startup tuning unavailable: ' + e);
}

try {
  process.chdir(decodeURIComponent(new URL('.', import.meta.url).pathname));
} catch (e) { /* cwd 已是代码目录时忽略 */ }
console.log('[bootstrap] importing app.js');
try { await import('./app.js'); console.log('[bootstrap] app.js imported'); }
catch (e) { console.error('[bootstrap] import failed: ' + (e && e.stack || e)); }
