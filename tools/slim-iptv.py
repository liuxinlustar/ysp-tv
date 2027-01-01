#!/usr/bin/env python3
"""把上游 akiralereal/iptv 的完整运行包瘦身成 App 内置的 iptv.zip。

用法: python3 tools/slim-iptv.py <原始.zip> <输出.zip>      （需要 ffmpeg）

原始包 = 上游源码 + `npm install --omit=dev` 的 node_modules，文件直接放在 zip 根目录。
瘦身只去掉电视上用不到的东西，服务的功能和对外接口不变：
  1. 依赖只留真正会 import 到的几个包；puppeteer 换成一启动就报错的替身
     （它要拉起桌面 Chrome，安卓上本来就没有，上游会按「浏览器不可用」处理）；
  2. 去掉仓库截图、Docker / 发版脚本、类型声明、sourcemap、文档；
  3. 台标压成 256 色调色板，教程短片重新编码；
  4. zip 内不压缩：APK 打包时会把整个文件压一遍，跨文件的重复内容才压得掉。
"""
import collections, concurrent.futures, json, math, pathlib, shutil, struct, subprocess, sys, tempfile, zipfile, zlib

# quickjs 两个包是 extractors/nantong 动态 import 的，漏掉不会报启动错误，只会少频道
ROOT_DEPS = ['@jitl/quickjs-wasmfile-release-sync', 'node-fetch', 'proxy-chain', 'qrcode',
             'quickjs-emscripten-core', 'socks', 'undici']
SKIP_DEPS = {'qrcode': {'yargs'}}              # 只有它的命令行工具才用
# 根目录的 IPTV*.m3u 看着像数据，其实服务启动时要读，不能删。bootstrap.mjs 由 App 每次启动时写入
DROP = ['Resources', 'logo-remote', 'Dockerfile', 'docker-compose.yml', 'bump-version.js',
        'fetchURLByAndroid720p.js', 'package-lock.json', 'bootstrap.mjs',
        'scripts', '.github', '.gitignore', '.gitattributes', '.dockerignore']
DEAD_SUFFIX = ('.map', '.ts', '.mts', '.cts', '.md', '.markdown', '.flow')
STUB = '''// 安卓上没有可用的 Chrome，真正的 puppeteer 只会白占安装包。
const fail = async () => { throw new Error('此设备不支持浏览器功能') }
export const launch = fail
export const connect = fail
export const executablePath = () => ''
export default { launch, connect, executablePath }
'''


def closure(nm):
    keep, todo = set(), list(ROOT_DEPS)
    while todo:
        name = todo.pop()
        if name in keep:
            continue
        pkg = json.loads((nm / name / 'package.json').read_text('utf8'))
        keep.add(name)
        todo += [d for d in pkg.get('dependencies', {}) if d not in SKIP_DEPS.get(name, ())]
    return keep


def replace_if_smaller(src, tmp):
    if tmp.exists() and 0 < tmp.stat().st_size < src.stat().st_size:
        shutil.move(tmp, src)
    else:
        tmp.unlink(missing_ok=True)


def ffmpeg(src, tmp, *args):
    subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', str(src), *args, str(tmp)], check=True)
    replace_if_smaller(src, tmp)


def palette_of(hist, size=256):
    """中位切分：hist 是 {(r,g,b,a): 个数}，返回 (调色板, 颜色→下标)。"""
    boxes = [list(hist)]
    while len(boxes) < size:
        best, axis, span = None, 0, 0
        for i, box in enumerate(boxes):
            if len(box) < 2:
                continue
            for c in range(4):
                v = [x[c] for x in box]
                w = (max(v) - min(v)) * math.sqrt(sum(hist[x] for x in box))
                if w > span:
                    best, axis, span = i, c, w
        if best is None:
            break
        box = sorted(boxes.pop(best), key=lambda x: x[axis])
        half, acc, cut = sum(hist[x] for x in box) / 2, 0, 1
        for cut, x in enumerate(box[:-1], 1):
            acc += hist[x]
            if acc >= half:
                break
        boxes += [box[:cut], box[cut:]]
    pal, index = [], {}
    for i, box in enumerate(boxes):
        n = sum(hist[x] for x in box)
        pal.append(tuple(round(sum(x[c] * hist[x] for x in box) / n) for c in range(4)))
        index.update((x, i) for x in box)
    return pal, index


def png(path):
    """转成 256 色（带半透明）的 PNG；宽度超过 512 的先缩小。"""
    src = pathlib.Path(path)
    head = src.read_bytes()[:24]
    if head[:8] != b'\x89PNG\r\n\x1a\n':
        return                                  # 扩展名是 png、内容是别的格式
    w, h = struct.unpack('>II', head[16:24])
    if w > 512:
        w, h = 512, max(1, round(h * 512 / w))
    raw = subprocess.run(['ffmpeg', '-v', 'error', '-i', str(src), '-vf', f'scale={w}:{h}:flags=lanczos', '-frames:v', '1',
                          '-f', 'rawvideo', '-pix_fmt', 'rgba', '-'], check=True, capture_output=True).stdout
    # 先把每个通道并到 6 位，肉眼看不出差别，颜色数少一个量级
    low = raw.translate(bytes(min(255, (i & 0xfc) | (i >> 6)) for i in range(256)))
    px = [(0, 0, 0, 0) if low[i + 3] == 0 else (low[i], low[i + 1], low[i + 2], low[i + 3]) for i in range(0, len(low), 4)]
    pal, index = palette_of(collections.Counter(px))
    idx = bytes(index[p] for p in px)
    chunk = lambda t, d: struct.pack('>I', len(d)) + t + d + struct.pack('>I', zlib.crc32(t + d))
    out = (head[:8] + chunk(b'IHDR', struct.pack('>IIBBBBB', w, h, 8, 3, 0, 0, 0))
           + chunk(b'PLTE', b''.join(bytes(p[:3]) for p in pal)) + chunk(b'tRNS', bytes(p[3] for p in pal))
           + chunk(b'IDAT', zlib.compress(b''.join(b'\0' + idx[y * w:y * w + w] for y in range(h)), 9)) + chunk(b'IEND', b''))
    if len(out) < src.stat().st_size:
        src.write_bytes(out)


def mp4(src):
    ffmpeg(src, src.with_name(src.name + '.tmp.mp4'), '-c:v', 'libx264', '-preset', 'veryslow', '-crf', '30',
           '-pix_fmt', 'yuv420p', '-c:a', 'aac', '-b:a', '48k', '-movflags', '+faststart')


def main(src, out):
    with tempfile.TemporaryDirectory() as t:
        root = pathlib.Path(t)
        with zipfile.ZipFile(src) as z:
            for info in z.infolist():
                # 系统自带的 zip 命令不写 UTF-8 标记，照默认解出来中文台标全是乱码文件名，取图 404
                if not info.flag_bits & 0x800:
                    info.filename = info.filename.encode('cp437').decode('utf8')
                z.extract(info, root)
        for d in DROP:
            p = root / d
            shutil.rmtree(p) if p.is_dir() else p.unlink(missing_ok=True)
        for p in list(root.rglob('*.md')):          # 上游各目录的说明文档，运行时不读
            if 'node_modules' not in p.relative_to(root).parts:
                p.unlink()
        nm = root / 'node_modules'
        keep = closure(nm)
        for p in list(nm.iterdir()):
            if p.name.startswith('@'):
                for q in list(p.iterdir()):
                    if f'{p.name}/{q.name}' not in keep:
                        shutil.rmtree(q)
                if not any(p.iterdir()):
                    p.rmdir()
            elif p.name not in keep:
                shutil.rmtree(p) if p.is_dir() else p.unlink()
        # App 内的「更新服务」按目录是否存在判断依赖齐不齐，替身要叫原来的名字
        stub = nm / 'puppeteer'
        stub.mkdir()
        (stub / 'package.json').write_text('{"name":"puppeteer","version":"0.0.0-stub","type":"module","main":"index.js"}')
        (stub / 'index.js').write_text(STUB, 'utf8')
        for p in list(nm.rglob('*')):
            if p.is_file() and (p.name.endswith(DEAD_SUFFIX) and not p.name.upper().startswith('LICENSE')):
                p.unlink()
        files = [p for p in root.rglob('*') if p.is_file()]
        with concurrent.futures.ProcessPoolExecutor(6) as ex:
            list(ex.map(png, [str(p) for p in files if p.suffix == '.png' and p.stat().st_size > 2048]))
        for p in files:
            if p.suffix == '.mp4':
                mp4(p)
        with zipfile.ZipFile(out, 'w', zipfile.ZIP_STORED) as z:
            for p in sorted((p for p in root.rglob('*') if p.is_file()), key=lambda p: (p.suffix, str(p))):
                info = zipfile.ZipInfo(p.relative_to(root).as_posix(), (2026, 1, 1, 0, 0, 0))
                z.writestr(info, p.read_bytes())
        print('依赖:', ' '.join(sorted(keep)))
    print('%.1f MB -> %.1f MB（未压缩）' % (pathlib.Path(src).stat().st_size / 1e6, pathlib.Path(out).stat().st_size / 1e6))


if __name__ == '__main__':
    main(*sys.argv[1:3])
