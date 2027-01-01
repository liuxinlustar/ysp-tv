/*
 * 央视频 TV 版 —— 注入脚本
 * ------------------------------------------------------------------
 * 目标：
 *   1. 页面上只留下播放画面，播放器钉成全屏，其余部分全部清掉
 *   2. 登录弹窗 / 下载横幅 / 右侧节目单等浮层一律清除
 *   3. 换台时让播放器组件自己重新加载，页面本身不刷新
 *   4. 把「正在播」和播放状态回报给原生层
 *
 * 判定原则（刻意为之）：**不依赖任何 class 名**。
 *   网页的 class 随时会改，这里全部按「节点在不在播放器路径上」
 *   「位置」和「面积」来判断。全部代码 ES5 风格，兼容老内核。
 * ------------------------------------------------------------------
 */
(function () {
    'use strict';

    if (window.__YSPTV) {
        try { window.__YSPTV.rescan(); } catch (e) {}
        return;
    }

    /* ================= 常量 ================= */

    var HIDDEN_ATTR = 'data-ysptv-hidden';
    var MIN_CHROME = 60;              // 播放判定所需最低要求，不做版本分支，仅记录

    /* ================= 状态 ================= */

    var S = {
        video: null,          // 当前认定的播放器元素
        chanIndex: -1,
        chanPid: '',
        switching: false,     // 换台进行中
        switchVer: 0,         // 换台前的 mediaVer
        switchKey: '',        // 换台前的视频源标识
        switchVideo: null,    // 换台前的 video 元素
        mediaVer: 0,          // 播放器重新加载源的次数
        replayVer: 0,         // 点回看时的 mediaVer
        lastTime: -1,
        playTicks: 0,
        nowText: '',          // 从网页里读到的「正在播」
        nowAt: 0,
        pausedSince: 0,
        hidden: 0,            // 只记个数：存节点会让网页删掉的元素一直占着内存
        lastDeep: 0,
        parked: !!window.__YSPTV_PARK   // 原生播放器在播，网页只待命
    };

    /* ================= 小工具 ================= */

    function bridge(fn, arg) {
        try {
            if (window.AndroidTV && typeof window.AndroidTV[fn] === 'function') {
                window.AndroidTV[fn](arg);
            }
        } catch (e) {}
    }

    function qs(url, key) {
        var m = new RegExp('[?&#]' + key + '=([^&#]*)').exec(url || '');
        return m ? decodeURIComponent(m[1]) : '';
    }

    function isOurs(el) {
        if (!el || el.nodeType !== 1) return false;
        try {
            return el.id === '__ysptv_style' || !!el.getAttribute('data-ysptv');
        } catch (e) { return false; }
    }

    var Z = 2147483000;

    function isPlayerPath(el) {
        var v = S.video;
        while (v) {
            if (v === el) return true;
            v = v.parentNode;
        }
        return false;
    }

    function area(r) {
        return Math.max(0, r.width) * Math.max(0, r.height);
    }

    /* ================= 隐藏 / 恢复 ================= */

    function hideEl(el, why) {
        if (!el || el.nodeType !== 1) return;
        if (el === document.documentElement || el === document.body) return;
        if (el.tagName === 'SCRIPT' || el.tagName === 'STYLE' || el.tagName === 'LINK') return;
        if (isOurs(el) || isPlayerPath(el)) return;
        if (el.__yspHidden) return;
        try {
            el.style.setProperty('display', 'none', 'important');
            el.setAttribute(HIDDEN_ATTR, why || '1');
            el.__yspHidden = true;
            S.hidden++;
        } catch (e) {}
    }

    /* ================= 清晰度 ================= */

    /*
     * 网页播放器在主线程上解密每个分片，耗时与码率成正比。电视 CPU 弱时 1080P
     * 一个 5 秒的分片要解 7 秒以上，必然播一段停一段。降档是唯一能明显减负的办法。
     */
    var DEFS = ['fhd', 'shd', 'hd'];          // 1080P / 720P / 540P
    var DEF_KEY = '__ysptv_defn2_';           // 后面接 pid：各台的解密量差很多，分开记
    // 头一次降档多半是刚启动时别的活抢 CPU，十分钟后再试最高档；一天内又扛不住才记一天
    var DEF_TTL = 24 * 3600 * 1000, DEF_TTL1 = 10 * 60 * 1000;
    /*
     * 从 __YSPTV_DEFN0 起播（现在就是最高档）；起播档低于目标档时，缓冲够了再原地升上去。
     * def：正在取的档位；hls：属于哪个播放器实例；busy：正在要新地址。
     */
    var Q = { hls: null, def: '', at: 0, busy: false, tried: 0, seen: false, winAt: 0, winPos: 0, stalls: 0, low: 0 };

    function autoMode() { return DEFS.indexOf(window.__YSPTV_DEFN) < 0; }

    /** 想要的最高档：手动选了就用选的，自动则从 1080P 算起，扛不住的台记着低一档。 */
    function wantedDef(pid) {
        if (!autoMode()) return window.__YSPTV_DEFN;
        try {
            var o = JSON.parse(localStorage.getItem(DEF_KEY + pid) || 'null');
            if (o && DEFS.indexOf(o.defn) >= 0 && Date.now() - o.at < (o.n > 1 ? DEF_TTL : DEF_TTL1)) return o.defn;
        } catch (e) {}
        return DEFS[0];
    }

    /** 起播档：不高于目标档。 */
    function startDef(pid) {
        var a = DEFS.indexOf(window.__YSPTV_DEFN0), b = DEFS.indexOf(wantedDef(pid));
        return DEFS[Math.max(a, b)];
    }

    /** hls.js 默认拿第一个分片测速、扔掉再下一遍；这里只有一个档位，纯属浪费一两秒。 */
    function tuneHls() {
        try {
            var c = window.Hls && window.Hls.DefaultConfig;
            if (!c) return;
            c.testBandwidth = false;
            // 网页自己的后台线程脚本一启动就报错（a0b is not defined），每次都白等半秒再把首个分片重下一遍
            c.enableWorker = false;
            // 边下边解：整片一口气解完会占住主线程好几秒，期间按换台键没反应
            c.progressive = true;
            // CDN 偶尔收了请求就不回，默认要干等 10 秒；改成 3.5 秒没动静就重发
            ['manifestLoadPolicy', 'playlistLoadPolicy', 'fragLoadPolicy'].forEach(function (k) {
                var d = c[k] && c[k]['default'];
                if (!d) return;
                d.maxTimeToFirstByteMs = 3500;
                d.timeoutRetry = { maxNumRetry: 4, retryDelayMs: 0, maxRetryDelayMs: 0 };
            });
        } catch (e) {}
    }

    /**
     * Vue 创建组件时会执行 vm.方法名 = fn，借原型上的 setter 接住并包一层，
     * 这样第一次调用就已经是改过的。
     */
    function hookMethod(name, wrap) {
        if (Object.prototype.hasOwnProperty(name)) return;
        try {
            Object.defineProperty(Object.prototype, name, {
                configurable: true,
                enumerable: false,
                get: function () { return undefined; },
                set: function (fn) {
                    Object.defineProperty(this, name, {
                        configurable: true, enumerable: true, writable: true,
                        value: typeof fn === 'function' ? wrap(fn) : fn
                    });
                }
            });
        } catch (e) {}
    }

    /**
     * 播放器每处理一个视频单元就调一次 moduleActive，把十几个字节的标识交给 wasm。网页的写法是用
     * 混淆过的循环逐字节清零 2061 字节，每写一个字节还要经过 Vue 的取值器，电视上一半以上的 CPU
     * 耗在这里。这里只把清零和拷贝换成整块操作，传给 wasm 的内容、调用的接口都不变。
     */
    function hookCopy() {
        hookMethod('moduleActive', function (fn) {
            return function (mod, tag, mode) {
                if (!mod || typeof tag !== 'string' || mode !== this.UPDATEPLAYER || !this.MemoryExtend ||
                    !mod._jsmalloc || !mod._CMG_UpdatePlayer || !mod.HEAP8) {
                    return fn.apply(this, arguments);
                }
                var n = tag.length, ptr = 0;
                try {
                    ptr = mod._jsmalloc(n + this.MemoryExtend);
                    var heap = mod.HEAP8;          // 申请内存可能让堆搬家，必须申请之后再取
                    heap.fill(0, ptr, ptr + n + this.MemoryExtend);
                    for (var i = 0; i < n; i++) heap[ptr + i] = tag.charCodeAt(i);
                    var r = mod._CMG_UpdatePlayer(ptr);
                    if (r) {
                        r = r.toString(16);
                        while (r.length < 8) r = '0' + r;
                        window.vmpTag = r;
                    }
                    if (ptr) mod._jsfree(ptr);
                } catch (e) {}
                return 0;
            };
        });
    }

    function keepCache() {
        // 网页缓存一共才 20 MB，直播分片几十秒就能把几个大脚本挤出去，
        // 下次冷启动又要重新下载、重新编译。分片播完就没用了，不让它进缓存。
        var f = window.fetch;
        if (!f || f.__yspKeep) return;
        window.fetch = function (input, init) {
            try {
                var u = typeof input === 'string' ? input : (input && input.url) || '';
                if (/\.ts(\?|$)/.test(u)) {
                    return f.call(window, new Request(input, init), { cache: 'no-store' });
                }
            } catch (e) {}
            return f.apply(window, arguments);
        };
        window.fetch.__yspKeep = true;
    }

    /** 网页启动时会读上百次 cookie，每次都要跨进程，老电视上加起来要一秒。短时间内重复读就用刚读到的。 */
    function cacheCookie() {
        var d = Object.getOwnPropertyDescriptor(Document.prototype, 'cookie');
        if (!d || !d.get || !d.set || !d.configurable || d.get.__ysp) return;
        var val = '', at = -1e9;
        var get = function () {
            var now = performance.now();
            if (now - at > 300) { val = d.get.call(this); at = performance.now(); }
            return val;
        };
        get.__ysp = true;
        Object.defineProperty(Document.prototype, 'cookie', {
            configurable: true, enumerable: d.enumerable, get: get,
            set: function (x) { at = -1e9; d.set.call(this, x); }
        });
    }

    /**
     * 起播要依次请求校时、鉴权、令牌和视频，每个域名现建连接要三五百毫秒。
     * WebView 不支持 preconnect，就先各发一个空请求把连接建好。带不带 cookie 走的是两条连接。
     */
    function warmUp() {
        if (S.parked || window.__YSPTV_PARK || !/\/tv\//.test(location.pathname)) return;
        [['capi.yangshipin.cn', 'omit'], ['capi.yangshipin.cn', 'omit'],
            ['s.yangshipin.cn', 'omit'], ['s.yangshipin.cn', 'include'],
            ['csapi.yangshipin.cn', 'omit'],
            ['player-api.yangshipin.cn', 'omit'], ['player-api.yangshipin.cn', 'include'],
            ['h5access.yangshipin.cn', 'omit'], ['h5access.yangshipin.cn', 'include'],
            ['hlsliveali-cdn.ysp.cctv.cn', 'omit'], ['hlsliveali-cdn.ysp.cctv.cn', 'include']].forEach(function (x) {
            try {
                fetch('https://' + x[0] + '/favicon.ico', {
                    method: 'HEAD', mode: 'no-cors', credentials: x[1], cache: 'no-store'
                }).catch(function () {});
            } catch (e) {}
        });
    }

    /**
     * 分片数据往往早就到齐了，播放器会一块接一块地解，中间不停顿：按键进不来，解好的部分也送不进
     * 解码器。每读一块就让主线程歇一下，这两件事才有机会插进来。
     */
    function yieldReads() {
        var R = window.ReadableStreamDefaultReader;
        if (!R || R.prototype.__yspYield) return;
        var read = R.prototype.read;
        R.prototype.__yspYield = true;
        R.prototype.read = function () {
            return read.apply(this, arguments).then(function (r) {
                return new Promise(function (ok) { setTimeout(function () { ok(r); }, 0); });
            });
        };
    }

    /**
     * 首个分片进缓冲就已经能播了，但播放器马上去解下一片，主线程被占住，画面要晚一两秒才出来。
     * 先停一下取片，等画面动起来再继续。
     */
    function pictureFirst(hls) {
        if (hls.__yspFirst || !hls.pauseBuffering || !hls.resumeBuffering) return;
        hls.__yspFirst = true;
        hls.once(window.Hls.Events.FRAG_BUFFERED, function () {
            var v = hls.media, done = false;
            if (!v || (!v.paused && v.readyState >= 3 && v.currentTime > 0)) return;   // 已经在动了
            var go = function () {
                if (done) return;
                done = true;
                v.removeEventListener('playing', shown, true);
                try { hls.resumeBuffering(); } catch (e) {}
            };
            var shown = function () { setTimeout(go, 150); };
            hls.pauseBuffering();
            v.addEventListener('playing', shown, true);
            setTimeout(go, 1200);          // 首片太短或需要第二片才能起播时，不能一直停着
        });
    }

    /** 播放器内部对象不参与界面，告诉 Vue 别监听，省掉每次读写的开销。 */
    function plainPlayer() {
        try {
            if (window.Hls && !window.Hls.prototype.__v_skip) {
                Object.defineProperty(window.Hls.prototype, '__v_skip', { value: true });
                var load = window.Hls.prototype.loadSource;
                window.Hls.prototype.loadSource = function () {
                    try { pictureFirst(this); } catch (e) {}
                    return load.apply(this, arguments);
                };
            }
            var make = window.CMGDecModule;
            if (typeof make === 'function' && !make.__yspPlain) {
                window.CMGDecModule = function () {
                    var mod = make.apply(this, arguments);
                    try { Object.defineProperty(mod, '__v_skip', { value: true }); } catch (e) {}
                    return mod;
                };
                window.CMGDecModule.__yspPlain = true;
            }
        } catch (e) {}
    }

    function hookQuality() {
        // 第一次取流就用想要的档位，而不是先载 1080P 再切（那样要起播两次）
        hookMethod('getLiveUrlsByVid', function (fn) {
            return function (pid, vid, defn, adjust) {
                if (this && this.__yspRaw) return fn.apply(this, arguments);
                if (S.parked) return Promise.resolve();
                tuneHls();
                var want = startDef(pid);
                if (DEFS.indexOf(defn) < DEFS.indexOf(want)) { defn = want; adjust = 0; }
                return fn.call(this, pid, vid, defn, adjust);
            };
        });
        // 换台时网页先把地址清空，也会触发一次完整的播放器初始化，白占主线程
        hookMethod('liveInit', function (fn) {
            return function () {
                if (S.parked || !this || !this.videoSrc) return;
                plainPlayer();
                return fn.apply(this, arguments);
            };
        });
    }

    /** 从播放器往上找带某个方法的 Vue 组件。 */
    function vmWith(method) {
        var el = S.video || findVideo();
        while (el) {
            var vm = el.__vue__;
            if (vm && typeof vm[method] === 'function') return vm;
            el = el.parentNode;
        }
        return null;
    }

    function playerVm() {
        var vm = vmWith('getLiveUrlsByVid');
        return vm && vm.videoConfig ? vm : null;
    }

    /** 旧频道还在解密会占着主线程，先停掉再换。 */
    function closeOld() {
        var p = playerVm();
        try { if (p && p.myVideo && p.myVideo.closeHls) p.myVideo.closeHls(); } catch (e) {}
    }

    /** 网页把播放参数延后 300 毫秒才交给播放器，换成立即交。 */
    function quickConfig(tv) {
        if (tv.__yspQuick || typeof tv.setTvConfig !== 'function') return;
        tv.__yspQuick = true;
        tv.setTvConfig = function (pid, vid, poster, rights, pay) {
            tv.videoConfig = {
                pid: pid, vid: vid, poster: poster, isTV: true, autoplay: true,
                viewRights: rights, payType: pay
            };
        };
    }

    /** 停播待命：拆掉播放器、放掉硬件解码器，页面本身留着。 */
    function park() {
        S.parked = true;
        S.switching = false;
        closeOld();
        var vs = document.getElementsByTagName('video');
        for (var i = 0; i < vs.length; i++) {
            try { vs[i].pause(); vs[i].removeAttribute('src'); vs[i].load(); } catch (e2) {}
        }
    }

    /** 网页频道列表里已经没有、流还在的卫视：pid → 流编号。 */
    var UNLISTED = {
        '600190407': '2025560803',   // 山西
        '600190401': '2025561203',   // 内蒙古
        '600190403': '2025558003',   // 西藏
        '600190400': '2029795103',   // 陕西
        '600190406': '2025559103',   // 青海
        '600190737': '2025608503'    // 宁夏
    };

    function playUnlisted(tv, pid) {
        var now = tv.tvIndex, item = {};
        for (var k in now) item[k] = now[k];
        item.pid = pid;
        item.streamId = UNLISTED[pid];
        item.channelName = '';
        item.coverUrl = '';
        closeOld();
        tv.tvIndex = item;
        tv.nowPlayItem = '';
        tv.videoConfig = {
            pid: pid, vid: item.streamId, poster: '', isTV: true, autoplay: true,
            viewRights: now.viewRights, payType: now.payType
        };
    }

    function urlPid(url) { return qs(url, 'ysp') || qs(url, 'pid'); }

    /** 整页打开的是列表里没有的台：等网页的频道数据到了再换过去，期间不让借用的台出声。 */
    function openUnlisted() {
        var url = location.href, pid = qs(url, 'ysp');
        if (!pid || !UNLISTED[pid] || S.parked) return;
        S.parked = true;
        S.switching = true;
        var n = 0, timer = setInterval(function () {
            var tv = vmWith('changeTV');
            if (!S.parked || window.__YSPTV_PARK || ++n > 400) { clearInterval(timer); return; }
            if (!tv || !tv.tvIndex || !tv.tvIndex.parseDateList) return;
            clearInterval(timer);
            go(url, []);
        }, 100);
    }

    /**
     * 直接用网页自己的换台方法，比模拟点击可靠：不受频道页签是否渲染影响，也不用全页找文字。
     * 返回 false 表示页面结构变了，走老办法。
     */
    function vueSwitch(pid) {
        var tv = vmWith('changeTV');
        if (!tv || !tv.tvIndex) return false;
        if (String(tv.tvIndex.pid) === pid) {
            var p = playerVm();
            if (!p) return false;
            p.getLiveUrlsByVid(p.videoConfig.pid, p.videoConfig.vid);
            return true;
        }
        var lists = [].concat(tv.tvTabs || [], [tv.tabA || [], tv.tabB || []]);
        for (var i = 0; i < lists.length; i++) {
            var l = lists[i];
            for (var j = 0; l && j < l.length; j++) {
                if (l[j] && String(l[j].pid) === pid) {
                    quickConfig(tv);
                    closeOld();
                    tv.changeTV(l[j]);
                    return true;
                }
            }
        }
        if (UNLISTED[pid]) { playUnlisted(tv, pid); return true; }
        return false;
    }

    function playerHls() {
        var vm = playerVm();
        return vm && vm.myVideo && vm.myVideo.hls || null;
    }

    /**
     * 原地换档：另要一个该档位的播放列表地址，换给正在播的 hls.js。已缓冲的照播，
     * 之后的分片走新档位，画面不中断。借网页自己的取流方法，但结果写到影子对象上，不惊动页面。
     */
    function shift(def, why, after) {
        var vm = playerVm(), h = playerHls();
        var raw = vm && vm.$options && vm.$options.methods && vm.$options.methods.getLiveUrlsByVid;
        if (!raw || !h || Q.busy) return;
        var fake = Object.create(vm);
        ['oldWatchTime', 'currentRequestObj', 'videoUrl', 'videoInfo', 'currDef', 'errorInfos', 'reloadLive']
            .forEach(function (k) { Object.defineProperty(fake, k, { value: null, writable: true }); });
        Object.defineProperty(fake, 'myPoster', { value: { finishQuality: function () {} } });
        Object.defineProperty(fake, '__yspRaw', { value: true });
        Q.busy = true;
        var end = function () {
            Q.busy = false;
            // 等地址期间可能已经换台
            if (S.parked || Q.hls !== h || playerHls() !== h) return;
            var url = String(fake.videoUrl || '').replace(/^http:/, 'https:');
            var level = h.levels && h.levels[0];
            if (!/^https:/.test(url) || fake.currDef !== def || !level) return;
            level.url = [url];
            bridge('log', 'defn ' + Q.def + ' -> ' + def + ' (' + why + ')');
            Q.def = def;
            Q.at = Date.now();
            Q.winAt = 0;
            if (after) after();
        };
        try {
            raw.call(fake, vm.videoConfig.pid, vm.videoConfig.vid, def, 0).then(end, end);
        } catch (e) { Q.busy = false; }
    }

    function stepDown(why) {
        var vm = playerVm();
        var i = DEFS.indexOf(Q.def);
        if (!vm || Q.busy || i < 0 || i >= DEFS.length - 1) return;
        try {
            var k = DEF_KEY + vm.videoConfig.pid, o = JSON.parse(localStorage.getItem(k) || 'null'), t = Date.now();
            // 同一轮里从 1080P 连降到 540P 只算一次
            var n = !o || t - o.at > DEF_TTL ? 1 : t - o.at < DEF_TTL1 ? (o.n || 1) : (o.n || 1) + 1;
            localStorage.setItem(k, JSON.stringify({ defn: DEFS[i + 1], at: t, n: n }));
        } catch (e) {}
        bridge('log', 'defn too heavy: ' + Q.def + ' (' + why + ')');
        shift(DEFS[i + 1], why);
    }

    /*
     * 网络断上十几秒，hls.js 重试用完就彻底不再拉流，网络恢复了画面也一直停着。
     * 画面停住且播放列表不再更新时重新拉流；连续不行就换个新地址（旧地址可能已过期）。
     */
    var F = { pos: -1, since: 0, at: 0, n: 0 };

    function watchFreeze(v, h, now) {
        if (v.currentTime !== F.pos) {
            if (F.n) { bridge('log', 'resumed #' + F.n); Q.at = now; Q.winAt = 0; Q.low = 0; Q.tried = 0; }
            F.pos = v.currentTime; F.since = now; F.n = 0;
            return false;
        }
        if (now - F.since < 4000) return false;
        var d = h.levels && h.levels[0] && h.levels[0].details;
        if (d && !(d.age > 15)) return false;
        if (now - F.at < 10000) return true;
        F.at = now;
        F.n++;
        bridge('log', 'frozen, reload #' + F.n);
        // 刚才的降档是断网造成的，不是这个台带不动，不能记一天
        try {
            var k = DEF_KEY + playerVm().videoConfig.pid, o = JSON.parse(localStorage.getItem(k) || 'null');
            if (o && now - o.at < 90000) localStorage.removeItem(k);
        } catch (e) {}
        var go = function () { try { h.startLoad(-1); } catch (e) {} };
        if (F.n % 2 === 0) shift(Q.def, 'new url', go);
        else go();
        return true;
    }

    /** 每个心跳调一次：缓冲够了就升到目标档；播放跟不上或缓冲快见底就降档。 */
    function watchQuality() {
        var v = S.video;
        if (!v || S.parked || S.switching) return;
        var h = playerHls();
        if (!h) return;
        var now = Date.now();
        if (h !== Q.hls) {
            var vm = playerVm();
            Q.hls = h; Q.def = vm.currDef || ''; Q.at = now; Q.busy = false; Q.tried = 0;
            Q.seen = false; Q.winAt = 0; Q.low = 0;
            F.pos = -1; F.n = 0; F.at = 0;
            return;
        }
        if (v.paused || v.readyState < 1) { Q.winAt = 0; F.pos = -1; return; }
        if (Q.seen && h.media === v && watchFreeze(v, h, now)) return;
        if (!Q.seen) {
            if (v.currentTime > 0.5 && v.readyState >= 3) { Q.seen = true; Q.at = now; }
            return;
        }
        var b = v.buffered;
        // 换台时旧播放器先拆掉、缓冲清空，那不是卡顿，不能算到这个台头上
        if (h.media !== v || !b.length) { Q.winAt = 0; Q.low = 0; return; }
        var ahead = b.end(b.length - 1) - v.currentTime;
        var cur = DEFS.indexOf(Q.def), want = DEFS.indexOf(wantedDef(playerVm().videoConfig.pid));
        if (cur > want && !Q.busy && Q.tried < 3 && now - Q.at > 2000 && ahead > 7) {
            Q.tried++;
            Q.at = now;
            shift(DEFS[want], 'ahead ' + ahead.toFixed(1));
            return;
        }
        // 直播列表只有三段，换档后要等下一次刷新才有新片，缓冲会先沉一下，不算跟不上
        if (!autoMode() || now - Q.at < 15000) return;
        // 播放列表都拉不到，是网络的问题，降档没用
        var det = h.levels && h.levels[0] && h.levels[0].details;
        if (det && det.age > 12) { Q.winAt = 0; Q.low = 0; return; }
        if (!Q.winAt) { Q.winAt = now; Q.winPos = v.currentTime; Q.stalls = 0; return; }
        if (v.readyState < 3) Q.stalls++;
        // 缓冲还有一点时就降，别等真的停住
        Q.low = ahead < 1.5 ? Q.low + 1 : 0;
        if (Q.low >= 2) { Q.low = 0; stepDown('ahead ' + ahead.toFixed(1)); return; }
        if (now - Q.winAt < 20000) return;
        var ratio = (v.currentTime - Q.winPos) * 1000 / (now - Q.winAt), stalls = Q.stalls;
        Q.winAt = now; Q.winPos = v.currentTime; Q.stalls = 0;
        if (ratio < 0.93 || stalls >= 4) stepDown('ratio ' + ratio.toFixed(2) + ' stalls ' + stalls);
    }

    /* ================= 找播放器 ================= */

    function score(v) {
        var r;
        try { r = v.getBoundingClientRect(); } catch (e) { r = { width: 0, height: 0 }; }
        var a = area(r);
        var nat = (v.videoWidth || 0) * (v.videoHeight || 0);
        var s = Math.max(a, 1) * (nat > 0 ? 4 : 1);
        if (!v.paused && !v.ended) s *= 3;
        if (v.readyState >= 2) s *= 2;
        return s;
    }

    function findVideo() {
        var vs = document.getElementsByTagName('video');
        var best = null, bestS = -1;
        for (var i = 0; i < vs.length; i++) {
            var s = score(vs[i]);
            if (s > bestS) { bestS = s; best = vs[i]; }
        }
        return best;
    }

    /**
     * 刚换台时硬件解码器偶尔会报一次解码错误，网页不处理，画面就一直黑着。
     * 先让 hls.js 重挂媒体（最快），还不行就重新取流。
     */
    var R = { at: 0, n: 0 };
    function recover(v) {
        var err = v.error;
        if (!err || S.parked || !(v.currentSrc || v.src)) return;
        if (v !== S.video && v !== findVideo()) return;
        var now = Date.now();
        if (now - R.at > 30000) R.n = 0;
        R.at = now;
        R.n++;
        bridge('log', 'media error ' + err.code + ' #' + R.n + ' ' + String(err.message || '').slice(0, 120));
        if (R.n > 4) return;
        var vm = playerVm();
        var inner = vm && vm.myVideo;
        try {
            if (R.n <= 2 && inner && inner.hls && inner.hls.recoverMediaError) {
                inner.hls.recoverMediaError();
                var p = v.play();
                if (p && p.catch) p.catch(function () {});
            } else if (vm) {
                vm.getLiveUrlsByVid(vm.videoConfig.pid, vm.videoConfig.vid);
            }
        } catch (e) {}
    }

    function attachMedia(v) {
        if (!v || v.__yspBound) return;
        v.__yspBound = true;
        var bump = function () { S.mediaVer++; };
        var evs = ['loadstart', 'emptied', 'loadedmetadata'];
        for (var i = 0; i < evs.length; i++) {
            v.addEventListener(evs[i], bump, true);
        }
        // 画面一动就上报，不等 0.5 秒一次的心跳攒够次数
        var shown = function (e) {
            // playing 之后主线程马上会去解密下一片，timeupdate 要晚一两秒才轮到，所以两个都听
            if (S.parked || (e.type !== 'playing' && !isPlaying())) return;
            if (v !== S.video) {
                if (v !== findVideo()) return;
                S.video = v;
                pin(v);
            }
            if (!(v.currentSrc || v.src) || v.readyState < 3) return;
            if (S.switching) {
                if (!reloadedSince({ video: S.switchVideo, ver: S.switchVer, key: S.switchKey })) return;
                S.switching = false;
            } else if (v.__yspShown === S.mediaVer) return;
            v.__yspShown = S.mediaVer;
            report(true);
        };
        v.addEventListener('timeupdate', shown, true);
        v.addEventListener('playing', shown, true);
        v.addEventListener('error', function () { recover(v); }, true);
    }

    /* ================= 钉住播放器 ================= */

    function pin(v) {
        var s = v.style;
        s.setProperty('position', 'fixed', 'important');
        s.setProperty('left', '0', 'important');
        s.setProperty('top', '0', 'important');
        s.setProperty('right', 'auto', 'important');
        s.setProperty('bottom', 'auto', 'important');
        s.setProperty('width', '100vw', 'important');
        s.setProperty('height', '100vh', 'important');
        s.setProperty('min-width', '0', 'important');
        s.setProperty('min-height', '0', 'important');
        s.setProperty('max-width', 'none', 'important');
        s.setProperty('max-height', 'none', 'important');
        s.setProperty('margin', '0', 'important');
        s.setProperty('padding', '0', 'important');
        s.setProperty('border', '0', 'important');
        s.setProperty('transform', 'none', 'important');
        s.setProperty('object-fit', 'contain', 'important');
        s.setProperty('background-color', '#000', 'important');
        s.setProperty('z-index', String(Z + 1), 'important');
        s.setProperty('visibility', 'visible', 'important');
        s.setProperty('opacity', '1', 'important');
        s.setProperty('display', 'block', 'important');
        // 注意：这里刻意不设 pointer-events:none。
        // 一旦设为 none，document.elementsFromPoint 就看不到播放器了，
        // 下面「谁压住了画面」的判定会失效。
        unlockAncestors(v);
    }

    /**
     * 解除祖先上的「层叠上下文 / 裁剪」，否则 position:fixed 会被困在
     * 祖先的包含块里，画面就不会真的铺满屏幕。
     */
    function unlockAncestors(v) {
        var p = v.parentNode, guard = 0;
        while (p && p.nodeType === 1 && p !== document.documentElement && guard++ < 40) {
            try {
                var s = p.style;
                s.setProperty('transform', 'none', 'important');
                s.setProperty('filter', 'none', 'important');
                s.setProperty('backdrop-filter', 'none', 'important');
                s.setProperty('perspective', 'none', 'important');
                s.setProperty('contain', 'none', 'important');
                s.setProperty('will-change', 'auto', 'important');
                s.setProperty('opacity', '1', 'important');
                s.setProperty('clip-path', 'none', 'important');
                s.setProperty('-webkit-mask', 'none', 'important');
                s.setProperty('mask', 'none', 'important');
                s.setProperty('overflow', 'visible', 'important');
                s.setProperty('z-index', 'auto', 'important');
                s.setProperty('isolation', 'auto', 'important');
            } catch (e) {}
            p = p.parentNode;
        }
    }

    /* ================= 清理页面其余部分 ================= */

    /**
     * 结构性清理：从 body 一路走到播放器，路径之外的兄弟节点全部隐藏。
     * 这样顶栏、右侧节目单、底部推荐、挂在 body 上的弹窗会一起消失，
     * 而且完全不需要知道它们叫什么 class。
     */
    function hideOffPath() {
        var v = S.video;
        if (!v) return;
        var node = v, guard = 0;
        while (node && node !== document.body && node.parentNode && guard++ < 60) {
            var parent = node.parentNode;
            var kids = parent.children;
            if (kids) {
                for (var i = 0; i < kids.length; i++) {
                    if (kids[i] !== node) hideEl(kids[i], 'sibling');
                }
            }
            node = parent;
        }
    }

    /**
     * 浮层清理（按位置 + 面积）。
     *
     * hideOffPath() 已经按 DOM 结构把播放器路径之外的东西全清了，
     * 真正的浮层（登录弹窗 / 下载横幅 / 右侧节目单）本该在那里就被干掉。
     * 这里再做一遍纯几何扫描，只针对「定位过、面积够大、且压在画面中央
     * 或贴边横贯全屏」的节点，作为结构性清理的兜底。
     */
    function sweepFloats() {
        if (!document.body) return;
        var vw = window.innerWidth, vh = window.innerHeight;
        var minArea = vw * vh * 0.045;
        var all = document.body.getElementsByTagName('*');
        var n = all.length > 1500 ? 1500 : all.length;

        for (var i = 0; i < n; i++) {
            var el = all[i];
            if (el.__yspHidden || isOurs(el) || isPlayerPath(el)) continue;
            var tag = el.tagName;
            if (tag === 'VIDEO' || tag === 'SCRIPT' || tag === 'STYLE' || tag === 'LINK' ||
                tag === 'HEAD' || tag === 'META') continue;

            // 先做便宜的面积判断，再问计算样式，避免在电视盒子上把主线程拖死
            var r;
            try { r = el.getBoundingClientRect(); } catch (e) { continue; }
            if (r.width <= 0 || r.height <= 0) continue;
            if (area(r) < minArea) continue;

            var cs;
            try { cs = window.getComputedStyle(el); } catch (e2) { continue; }
            if (!cs) continue;
            var pos = cs.position;
            if (pos !== 'fixed' && pos !== 'absolute') continue;
            if (cs.display === 'none' || cs.visibility === 'hidden') continue;
            if (parseFloat(cs.opacity || '1') < 0.05) continue;

            // 压住画面中心？
            var coversCenter = r.left < vw * 0.78 && r.right > vw * 0.22 &&
                               r.top < vh * 0.78 && r.bottom > vh * 0.22;
            // 或者是一条横贯屏幕、贴着上下边缘的横幅
            var wideBand = r.width >= vw * 0.5 &&
                           (r.top <= vh * 0.14 || r.bottom >= vh * 0.86);

            if (coversCenter || wideBand) hideEl(el, 'float');
        }
    }

    /**
     * 兜底校验：在屏幕上取若干采样点，看谁压在播放器上面。
     * 这比任何选择器都可靠 —— 不管浮层是弹窗、横幅还是侧栏，
     * 只要它盖住了画面，就会被抓住。全部按「位置 + 面积」判断。
     */
    function sweepAbove() {
        if (!document.elementsFromPoint || !S.video) return;
        var vw = window.innerWidth, vh = window.innerHeight;
        var minArea = vw * vh * 0.03;
        var pts = [
            [0.50, 0.50], [0.20, 0.20], [0.80, 0.20], [0.20, 0.80], [0.80, 0.80],
            [0.50, 0.06], [0.50, 0.94], [0.04, 0.50], [0.96, 0.50]
        ];
        for (var i = 0; i < pts.length; i++) {
            var stack;
            try { stack = document.elementsFromPoint(vw * pts[i][0], vh * pts[i][1]); }
            catch (e) { continue; }
            for (var j = 0; j < stack.length; j++) {
                var el = stack[j];
                if (el === S.video || isPlayerPath(el) || isOurs(el)) break; // 到底了，下面的都在播放器后面
                var r;
                try { r = el.getBoundingClientRect(); } catch (e2) { continue; }
                if (area(r) < minArea) continue;
                hideEl(el, 'above');
            }
        }
    }

    /* ================= 从网页里读「正在播」 ================= */

    function looksLikeTime(t) {
        return /^\d{1,2}:\d{2}$/.test(t);
    }

    function looksLikeName(t) {
        if (!t) return false;
        t = t.replace(/\s+/g, ' ').trim();
        if (t.length < 2 || t.length > 60) return false;
        if (looksLikeTime(t)) return false;
        if (/^[\d\s:：\-—–.、]+$/.test(t)) return false;
        return /[\u4e00-\u9fa5A-Za-z]/.test(t);
    }

    /** 在一个节点附近找节目名：往后看兄弟，再往上找两层的后继兄弟。 */
    function nameNear(el) {
        var node = el, up = 0;
        while (node && up < 4) {
            var sib = node.nextElementSibling;
            var hop = 0;
            while (sib && hop < 3) {
                var cs2;
                try { cs2 = window.getComputedStyle(sib); } catch (e) { cs2 = null; }
                if (cs2 && cs2.display !== 'none') {
                    var t = (sib.textContent || '').replace(/\s+/g, ' ').trim();
                    if (looksLikeName(t)) return t;
                }
                sib = sib.nextElementSibling;
                hop++;
            }
            node = node.parentNode;
            up++;
            if (node === document.body || !node) break;
        }
        return '';
    }

    /**
     * 网页侧栏的节目单是「时间 + 节目名」成对出现的，
     * 找出「时间 <= 现在」里最晚的那一条，就是正在播的栏目。
     * 只要 EPG 拿不到才会用到，属于兜底路径。
     */
    function readNowPlaying() {
        var nowD = new Date();
        var cur = nowD.getHours() * 60 + nowD.getMinutes();
        var bestMin = -1, best = '';

        var nodes = document.querySelectorAll('span, div, p, em, i, b, strong, li');
        var n = nodes.length > 6000 ? 6000 : nodes.length;
        for (var i = 0; i < n; i++) {
            var el = nodes[i];
            if (el.children && el.children.length > 0) continue;
            var t = (el.textContent || '').trim();
            if (!looksLikeTime(t)) continue;
            var hp = t.split(':');
            var mins = parseInt(hp[0], 10) * 60 + parseInt(hp[1], 10);
            if (mins > cur || mins < bestMin) continue;
            var nm = nameNear(el);
            if (!nm) continue;
            bestMin = mins;
            best = nm;
        }

        if (!best) best = readNowPlayingLabel();
        return best;
    }

    /** 再加一层兜底：找「正在播出 / 正在直播」之类的标签，取它旁边或后面的文字。 */
    function readNowPlayingLabel() {
        var nodes = document.querySelectorAll('span, div, p, em, i, b, strong');
        var n = nodes.length > 6000 ? 6000 : nodes.length;
        for (var i = 0; i < n; i++) {
            var el = nodes[i];
            if (el.children && el.children.length > 0) continue;
            var t = (el.textContent || '').replace(/\s+/g, ' ').trim();
            if (t === '正在播出' || t === '正在直播' || t === '正在播放' || t === '直播中') {
                var p = el.parentNode, up = 0;
                while (p && up < 3) {
                    var txt = (p.textContent || '').replace(/\s+/g, ' ').replace(t, '').trim();
                    if (looksLikeName(txt)) return txt;
                    p = p.parentNode;
                    up++;
                }
            }
        }
        return '';
    }

    /* ================= 自动起播 ================= */

    function tryPlay() {
        var v = S.video;
        if (!v || !v.paused) { S.pausedSince = 0; return; }
        if (!S.pausedSince) { S.pausedSince = Date.now(); return; }
        // 还没有数据时 play() 没用，网页自己会在清单就绪后起播
        if (!(v.currentSrc || v.src)) return;
        if (Date.now() - S.pausedSince < (v.readyState >= 2 ? 500 : 2500)) return;

        try {
            v.muted = false;
            var p = v.play();
            // 只有浏览器要求「用户手势」时才点画面。平时点会被网页当成「暂停」，
            // 和上面的 play() 互相打架，画面永远出不来。
            if (p && p.catch) p.catch(function (e) {
                if (e && e.name === 'NotAllowedError' && v.paused) {
                    try { clickAtCenter(v); } catch (e2) {}
                }
            });
        } catch (e) {}
        S.pausedSince = Date.now();
    }

    function clickAtCenter(target) {
        var r = target.getBoundingClientRect();
        var x = r.left + r.width / 2;
        var y = r.top + r.height / 2;
        var el = document.elementFromPoint(x, y) || target;
        var opts = { bubbles: true, cancelable: true, clientX: x, clientY: y, view: window };
        var types = ['mousedown', 'mouseup', 'click'];
        for (var i = 0; i < types.length; i++) {
            var ev;
            try { ev = new MouseEvent(types[i], opts); }
            catch (e) {
                ev = document.createEvent('MouseEvents');
                ev.initMouseEvent(types[i], true, true, window, 0, x, y, x, y, false, false, false, false, 0, null);
            }
            try { el.dispatchEvent(ev); } catch (e2) {}
        }
    }

    /* ================= 播放状态 ================= */

    function isPlaying() {
        var v = S.video;
        if (!v) return false;
        if (v.paused || v.ended) return false;
        if (v.readyState < 2) return false;
        if (!(v.currentTime > 0.2)) return false;
        return true;
    }

    function videoKey() {
        var v = S.video;
        if (!v) return '';
        try { return v.currentSrc || v.src || ''; } catch (e) { return ''; }
    }

    /** 播放器是否真的重新加载了片源（换台成功的判据）。 */
    function reloadedSince(snap) {
        if (!S.video) return false;
        // 停掉旧台也会清空地址、触发 emptied；没有新片源就不算
        if (!S.video.getAttribute('src') && !S.video.srcObject && !S.video.querySelector('source')) return false;
        if (S.video !== snap.video) return true;      // video 元素被换掉了
        if (S.mediaVer > snap.ver) return true;       // 触发了 loadstart / emptied / loadedmetadata
        if (videoKey() !== snap.key) return true;     // 源地址变了
        return false;
    }

    function snapshot() {
        return { video: S.video, ver: S.mediaVer, key: videoKey() };
    }

    /* ================= 换台 ================= */

    function hardNav(url) {
        try {
            document.documentElement.style.setProperty('background-color', '#000', 'important');
            if (document.body) document.body.style.setProperty('background-color', '#000', 'important');
        } catch (e) {}
        try {
            // 地址已经等于目标（比如软换台失败后的重试），直接 reload，否则 replace
            var same = location.href.split('#')[0] === url.split('#')[0];
            if (same) { location.replace(url); location.reload(); }   // 前一句只为更新 # 后面的部分
            else location.replace(url);
        } catch (e2) {
            try { location.href = url; } catch (e3) {}
        }
    }

    /**
     * 点击站点自己的频道项。
     *
     * 实测结论：这个页面是 Vue2 + vue-router(history) 的 SPA，
     *   - history.pushState + popstate  → 会把播放器拆掉却不重建，页面直接白屏；
     *   - 直接 router.push 改 pid      → 页面进入「请求数据错误」状态，播放器也不重建；
     *   - 只有点它自己的频道入口，才是站内正常的换台路径（组件重新挂载、文档不动）。
     *
     * 这里按**可见文本**精确匹配频道名来找入口，同样不依赖 class 名。
     */
    function clickChannelItem(labels) {
        if (!labels || !labels.length) return false;
        var all = document.querySelectorAll('*');
        var n = all.length > 15000 ? 15000 : all.length;
        var best = null, bestPointer = false;

        for (var i = 0; i < n; i++) {
            var el = all[i];
            if (el.children && el.children.length > 0) continue;
            var t = (el.textContent || '').trim();
            if (!t) continue;
            var hit = false;
            for (var k = 0; k < labels.length; k++) {
                if (t === labels[k]) { hit = true; break; }
            }
            if (!hit) continue;

            // 更偏好「有 pointer 光标祖先」的那种，也就是真正的可点频道块
            var c = el, up = 0, pointer = false;
            while (c.parentElement && up < 5) {
                try { if (window.getComputedStyle(c).cursor === 'pointer') { pointer = true; break; } } catch (e) {}
                c = c.parentElement; up++;
            }
            if (pointer) { best = el; bestPointer = true; }        // pointer 的直接采纳，后面不再覆盖
            else if (!bestPointer && !best) best = el;
        }
        if (!best) return false;

        var r;
        try { r = best.getBoundingClientRect(); } catch (e2) { r = { left: 0, top: 0, width: 0, height: 0 }; }
        var px = Math.round(r.left + r.width / 2), py = Math.round(r.top + r.height / 2);
        var types = ['mouseenter', 'mouseover', 'mousedown', 'mouseup', 'click'];
        for (var j = 0; j < types.length; j++) {
            var ev;
            try {
                ev = new MouseEvent(types[j], {
                    bubbles: true, cancelable: true, view: window, clientX: px, clientY: py
                });
            } catch (e3) {
                ev = document.createEvent('MouseEvents');
                ev.initMouseEvent(types[j], true, true, window, 0, px, py, px, py,
                        false, false, false, false, 0, null);
            }
            try { best.dispatchEvent(ev); } catch (e4) {}
        }
        return true;
    }

    /** 软换台之后盯一会儿；播放器没重新加载就退回整页跳转。 */
    function verifyOrFallback(url, snap, budgetMs, pid) {
        var t0 = Date.now(), again = false;
        var timer = setInterval(function () {
            // 取流接口偶尔收了请求就不回，别干等到整页重载：原地再要一次地址
            if (pid && !again && S.switching && !reloadedSince(snap) && Date.now() - t0 > 5000) {
                again = true;
                bridge('log', 'no source yet, ask again');
                try { vueSwitch(pid); } catch (e) {}
                return;
            }
            if (!S.switching || reloadedSince(snap) || Date.now() - t0 > budgetMs) {
                clearInterval(timer);
                if (!reloadedSince(snap)) hardNav(url);
            }
        }, 250);
    }

    /**
     * 换台入口。原生层会把 url 和该频道在站内频道栏里的候选名字一起传过来。
     *
     * 三级策略：
     *   1. 点站点自己的频道项（文档不刷新，播放器组件重新挂载）—— 最快，也是正路
     *   2. 站点要是暴露了换台钩子，用它
     *   3. 整页跳转兜底 —— 此时原生层黑幕盖满全屏，用户看不到网页原貌闪一下
     */
    function go(url, labels) {
        var pid = urlPid(url);
        var here = urlPid(location.href);
        try {
            // 地址栏不一定跟得上（换到列表外的台时不变），以网页自己的状态为准
            var cur = vmWith('changeTV');
            if (cur && cur.tvIndex && cur.tvIndex.pid) here = String(cur.tvIndex.pid);
        } catch (e) {}

        var wasParked = S.parked;
        S.parked = false;
        window.__YSPTV_PARK = false;
        S.switching = true;
        var snap = snapshot();
        S.switchVideo = snap.video;
        S.switchVer = snap.ver;
        S.switchKey = snap.key;
        S.playTicks = 0;

        try {
            if (pid && (wasParked || here !== pid) && vueSwitch(pid)) {
                verifyOrFallback(url, snap, 12000, pid);
                return 'VUE';
            }
        } catch (e0) {}

        if (pid && here === pid) {
            hardNav(url);                 // 同一个台（多半是失败后重试）
            return 'RETRY';
        }

        if (clickChannelItem(labels)) {
            verifyOrFallback(url, snap, 3400);
            return 'CLICK';
        }

        var hooked = false;
        if (typeof window.__yspSwitchToChannel === 'function') {
            try { hooked = window.__yspSwitchToChannel(pid) !== false; } catch (e) {}
        }
        if (hooked) {
            verifyOrFallback(url, snap, 2600);
            return 'HOOK';
        }

        hardNav(url);
        return 'HARD';
    }

    /* ================= 扫描主循环 ================= */

    function scan(deep) {
        if (S.parked) return;
        var v = findVideo();
        if (v && v !== S.video) {
            S.video = v;
            attachMedia(v);
            S.playTicks = 0;
            S.lastTime = -1;
        }
        if (!S.video) return;

        pin(S.video);
        hideOffPath();
        sweepAbove();

        var now = Date.now();
        if (deep || now - S.lastDeep > 8000) {
            S.lastDeep = now;
            sweepFloats();
        }
    }

    /* ================= 心跳 ================= */

    var lastNowAt = 0;

    function tick() {
        if (S.parked) return;
        try { scan(false); } catch (e) {}

        var v = S.video;
        var playing = false;

        if (v) {
            var t = v.currentTime;
            if (isPlaying()) {
                if (S.lastTime >= 0 && t !== S.lastTime) S.playTicks++;
                else S.playTicks = 0;
                playing = S.playTicks >= 2;   // 连续推进约 1 秒才算「画面稳定出来了」
            } else {
                S.playTicks = 0;
            }
            S.lastTime = t;
            tryPlay();
            watchQuality();
        }

        // 换台期间：只有播放器确实换了源，才承认画面就绪
        if (S.switching) {
            var snap = { video: S.switchVideo, ver: S.switchVer, key: S.switchKey };
            if (!playing || !reloadedSince(snap)) playing = false;
            else S.switching = false;
        }

        // 每 30 秒从网页里读一次（要遍历几千个节点，太勤会和解密抢主线程）「正在播」
        var nowMs = Date.now();
        if (nowMs - lastNowAt > 30000) {
            lastNowAt = nowMs;
            try {
                var t2 = readNowPlaying();
                if (t2) S.nowText = t2;
            } catch (e2) {}
        }

        report(playing);
    }

    function report(playing) {
        try {
            if (window.AndroidTV && typeof window.AndroidTV.onState === 'function') {
                var v = S.video;
                window.AndroidTV.onState(JSON.stringify({
                    playing: !!playing,
                    switching: !!S.switching,
                    now: S.nowText || '',
                    url: String(location.href).slice(0, 300),
                    idx: S.chanIndex,
                    // 播放器是不是已经在加载了 —— 原生层用它区分「在缓冲」和「彻底没动静」
                    readyState: v ? v.readyState : -1,
                    hasSrc: !!(v && (v.currentSrc || v.src)),
                    err: v && v.error ? v.error.code : 0
                }));
            }
        } catch (e) {}
    }

    /* ================= 页面基础样式 ================= */

    function baseStyle() {
        if (document.getElementById('__ysptv_style')) return;
        var st = document.createElement('style');
        st.id = '__ysptv_style';
        st.setAttribute('data-ysptv', '1');
        st.textContent =
            'html,body{background-color:#000 !important;margin:0 !important;' +
            'padding:0 !important;overflow:hidden !important;}' +
            'video{background-color:#000 !important;}';
        var host = document.head || document.documentElement;
        if (host) host.appendChild(st);
    }

    /* ================= 启动 ================= */

    function boot() {
        baseStyle();
        try { scan(true); } catch (e) {}
        if (window.MutationObserver) {
            var pending = false;
            var mo = new MutationObserver(function () {
                if (pending) return;
                pending = true;
                setTimeout(function () { pending = false; try { scan(false); } catch (e) {} }, 400);
            });
            try {
                mo.observe(document.documentElement, { childList: true, subtree: true });
            } catch (e) {}
        }
    }

    /* ================= 对外接口（原生层调用） ================= */

    window.__YSPTV = {
        version: 1,
        minChrome: MIN_CHROME,

        /** 原生注入后同步当前频道。 */
        setChannel: function (index, pid) {
            S.chanIndex = index;
            S.chanPid = pid;
            return true;
        },

        /** 换台。labels 是该台在站内频道栏里的候选名字。返回 'CLICK' / 'HOOK' / 'HARD' / 'RETRY'。 */
        go: function (url, labels) {
            try { return go(url, labels); } catch (e) { return 'ERR'; }
        },

        /** 上次点回看之后，播放器有没有真的换片源。 */
        replayed: function () { return S.mediaVer > S.replayVer; },

        /** 回看：按节目名/开始时间在页面节目单里找可点项并点击。 */
        replay: function (name, start) {
            try {
                S.replayVer = S.mediaVer;
                var all = document.querySelectorAll('*');
                var n = all.length > 20000 ? 20000 : all.length;
                var best = null;
                for (var i = 0; i < n; i++) {
                    var el = all[i];
                    if (el.children && el.children.length > 0) continue;
                    var t = (el.textContent || '').trim();
                    if (t !== name && t.indexOf(name) < 0) continue;
                    var c = el, up = 0, pointer = false, hasStart = !start;
                    while (c && up < 6) {
                        try { if (window.getComputedStyle(c).cursor === 'pointer') pointer = true; } catch (e) {}
                        if (start && (c.textContent || '').indexOf(start) >= 0) hasStart = true;
                        c = c.parentElement; up++;
                    }
                    if (pointer && hasStart) { best = el; break; }
                    if (!best && hasStart) best = el;
                }
                if (!best) return 'NOTFOUND';
                var target = best, up2 = 0;
                while (target.parentElement && up2 < 4) {
                    try { if (window.getComputedStyle(target).cursor === 'pointer') break; } catch (e) {}
                    target = target.parentElement; up2++;
                }
                var r = target.getBoundingClientRect();
                var px = Math.round(r.left + r.width / 2), py = Math.round(r.top + r.height / 2);
                var types = ['mouseenter','mouseover','mousedown','mouseup','click'];
                for (var j = 0; j < types.length; j++) {
                    try { target.dispatchEvent(new MouseEvent(types[j],
                        {bubbles:true,cancelable:true,view:window,clientX:px,clientY:py})); } catch (e) {}
                }
                return 'CLICK';
            } catch (e) { return 'ERR'; }
        },

        /** 强制重扫一遍。 */
        rescan: function () {
            try { scan(true); } catch (e) {}
            return true;
        },

        /** 只清浮层，不动播放器。 */
        park: function () { try { park(); } catch (e) {} return true; },

        clean: function () {
            try {
                hideOffPath();
                sweepAbove();
                sweepFloats();
            } catch (e) {}
            return true;
        },

        state: function () {
            return JSON.stringify({
                hasVideo: !!S.video,
                playing: isPlaying(),
                switching: S.switching,
                readyState: S.video ? S.video.readyState : -1,
                currentTime: S.video ? S.video.currentTime : -1,
                now: S.nowText,
                hidden: S.hidden,
                url: String(location.href).slice(0, 300)
            });
        }
    };

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', boot, false);
    }
    boot();
    setTimeout(boot, 300);
    setTimeout(function () { try { scan(true); } catch (e) {} }, 1200);

    cacheCookie(); keepCache(); warmUp(); yieldReads(); hookCopy(); hookQuality();
    bridge('log', 'inject ready');

    openUnlisted();
    setInterval(tick, 500);
})();
