"""試験アプリのログ（PROBE の行）から、要約と合否を出す。"""
import re, sys

def kv(line):
    return dict(m.groups() for m in re.finditer(r'(\w+)=(\S+)', line))

lines = open(sys.argv[1], encoding='utf-8', errors='replace').read().splitlines()
# やり直し（release）があれば、最後の試行だけを数える
last_play = max((i for i, l in enumerate(lines) if l.startswith('play ')), default=0)
run = lines[last_play:]
stats = [kv(l) for l in run if l.startswith('stat ')]
errors = [l for l in lines if l.startswith('ERROR')]
decoder = next((kv(l).get('name') for l in run if l.startswith('videodecoder')), None)
fmt = next((l for l in run if l.startswith('videoformat')), '')
problems = []
if not decoder: problems.append('映像のデコーダが初期化されていない')
if errors: problems.append(f'ERROR が {len(errors)} 行')
if len(stats) >= 4:
    # 再生が始まってから 2 秒たった所から数える（始まるまでの待ちは firstframe の行で見る）
    started = next((i for i, x in enumerate(stats) if x.get('playing') == 'true'), 0)
    body = stats[started + 2:] if len(stats) - started >= 4 else stats[2:]
    first, last = body[0], body[-1]
    secs = len(body) - 1
    rendered = int(last['rendered']) - int(first['rendered'])
    dropped = int(last['dropped']) - int(first['dropped'])
    advance = (int(last['pos']) - int(first['pos'])) / 1000
    fps = rendered / secs if secs else 0
    stalls = sum(1 for s in body if s['fps'] in ('0.0', '0,0'))
    waits = sum(1 for s in body if s['state'] == '2')
    tunnel = last.get('tunneling') == 'true'
    print(f"== 要約: {secs} 秒 / 描画 {rendered} 枚 = 毎秒 {fps:.2f} 枚 / コマ落ち {dropped} 枚"
          f"({100*dropped/max(1,rendered+dropped):.2f}%) / 連続の最大 {last['maxConsecDropped']} / 位置の進み {advance:.1f} 秒"
          f" / 描画 0 の秒 {stalls} / 読み込み待ちの秒 {waits} / 長さ {last['dur']} ms / トンネル {tunnel}")
    print(f"   デコーダ: {decoder} / {fmt[:160]}")
    if tunnel: print('   注意: トンネルモードではコマ落ちの数が増えないので、コマ落ち 0 は判定に使わない')
    if not tunnel and dropped > 0.001 * max(1, rendered): problems.append('コマ落ちが 0.1% を超える')
    if stalls: problems.append(f'描画が止まった秒が {stalls}')
    if waits: problems.append(f'読み込み待ちの秒が {waits}')
    if secs and advance < 0.99 * secs: problems.append('位置の進みが実時間より遅い')
    if not any(abs(fps - t) < 0.01 * t for t in (23.976, 24, 25, 29.97, 30, 50, 59.94, 60)): problems.append('毎秒の枚数が決まった値に合わない')
    if int(last['dur']) < 0: problems.append('長さが取れていない')
else:
    problems.append('計測の行が足りない')
deltas = {}
for l in run:
    if l.startswith('ptsdelta '):
        for k, v in re.findall(r'(-?\d+)ms=(\d+)', l): deltas[int(k)] = deltas.get(int(k), 0) + int(v)
if deltas: print('   絵の時刻の間隔: ' + ' '.join(f'{k}ms×{v}' for k, v in sorted(deltas.items())))
# SurfaceFlinger が受け取った絵の、実際の表示の間隔
if len(sys.argv) > 2:
    try:
        rows = [r.split() for r in open(sys.argv[2]).read().splitlines()[2:]]
        t = [int(r[1]) for r in rows if len(r) == 3 and r[1] not in ('0', '9223372036854775807')]
        d = sorted((b - a) / 1e6 for a, b in zip(t, t[1:]))
        if d: print(f"   表示の間隔(SurfaceFlinger): 中央 {d[len(d)//2]:.1f} ms / 最大 {d[-1]:.1f} ms / 50ms 超 {sum(1 for x in d if x > 50)} 回 / {len(d)} 枚")
    except Exception as e:
        print(f'   表示の間隔は読めなかった: {e}')
print('== 判定: ' + ('合格（数の上では。絵が正しいかは別に確かめる）' if not problems else '不合格: ' + ' / '.join(problems)))
sys.exit(1 if problems else 0)
