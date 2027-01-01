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
try {
  nodeModule.registerHooks({
    load(url, context, nextLoad) {
      const result = nextLoad(url, context);
      const patches = PATCHES.filter(p => url.endsWith(p.file) && !url.includes('/node_modules/'));
      if (!patches.length || result.source == null) return result;
      let source = typeof result.source === 'string'
        ? result.source : new TextDecoder().decode(result.source);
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
