// 試験の素材を開発機から配る HTTP サーバ。範囲つきの読み取り（Range）に 206 で応える。
// 使い方: node serve.mjs <フォルダ> [ポート]
import http from 'node:http'
import fs from 'node:fs'
import path from 'node:path'
const root = path.resolve(process.argv[2] ?? '.')
const port = Number(process.argv[3] ?? 8765)
http.createServer((req, res) => {
  const file = path.join(root, path.normalize(decodeURIComponent(new URL(req.url, 'http://x').pathname)))
  if (!file.startsWith(root + path.sep) || !fs.existsSync(file) || !fs.statSync(file).isFile()) { res.writeHead(404).end(); return }
  const size = fs.statSync(file).size
  const m = /^bytes=(\d*)-(\d*)$/.exec(req.headers.range ?? '')
  let start = 0, end = size - 1, code = 200
  if (m) {
    if (m[1] === '') start = Math.max(0, size - Number(m[2]))
    else { start = Number(m[1]); if (m[2] !== '') end = Math.min(end, Number(m[2])) }
    if (start >= size || start > end) { res.writeHead(416, { 'Content-Range': `bytes */${size}` }).end(); return }
    code = 206
  }
  const head = { 'Content-Length': end - start + 1, 'Accept-Ranges': 'bytes', 'Content-Type': 'application/octet-stream' }
  if (code === 206) head['Content-Range'] = `bytes ${start}-${end}/${size}`
  res.writeHead(code, head)
  if (req.method === 'HEAD') { res.end(); return }
  fs.createReadStream(file, { start, end }).pipe(res)
}).listen(port, () => console.log(`serving ${root} on :${port}`))
