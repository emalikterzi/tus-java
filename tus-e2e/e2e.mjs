// End-to-end tests: the official tus-js-client against a running server.
//
//   node e2e.mjs --endpoint=http://127.0.0.1:18080/files --verify=file:/path/to/upload/dir
//   node e2e.mjs --endpoint=http://127.0.0.1:18080/files --verify=s3:http://127.0.0.1:19090/bucket/prefix/
//
// Every upload is checked byte for byte (SHA-256) against what the store holds afterwards.

import * as tus from 'tus-js-client'
import { createHash, randomBytes } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { join } from 'node:path'
import { Readable } from 'node:stream'

const args = Object.fromEntries(process.argv.slice(2).map((arg) => {
  const [key, ...value] = arg.replace(/^--/, '').split('=')
  return [key, value.join('=')]
}))
const endpoint = args.endpoint ?? 'http://127.0.0.1:1080/files'
const verify = args.verify ?? ''
const label = args.label ?? endpoint
const maxSize = Number(args['max-size'] ?? 64 * 1024 * 1024)
const only = args.only ? new RegExp(args.only) : null

const MiB = 1024 * 1024

// ------------------------------------------------------------------ helpers

function data(size) {
  return randomBytes(size)
}

function sha256(buffer) {
  return createHash('sha256').update(buffer).digest('hex')
}

/** Runs one upload to the end; resolves with the upload, rejects with its error. */
function upload(input, options = {}) {
  return new Promise((resolve, reject) => {
    const u = new tus.Upload(input, {
      endpoint,
      retryDelays: [],
      metadata: { filename: 'e2e.bin', filetype: 'application/octet-stream' },
      ...options,
      onSuccess() {
        resolve(u)
      },
      onError(error) {
        reject(error)
      },
    })
    u.start()
  })
}

/** Starts an upload and pauses it (abort without termination) once `bytes` were acknowledged. */
function uploadUntil(input, bytes, options = {}) {
  return new Promise((resolve, reject) => {
    const u = new tus.Upload(input, {
      endpoint,
      retryDelays: [],
      ...options,
      onChunkComplete(_chunk, accepted) {
        if (accepted >= bytes) {
          u.abort().then(() => resolve(u), reject)
        }
      },
      onSuccess() {
        reject(new Error('upload finished before it could be paused'))
      },
      onError: reject,
    })
    u.start()
  })
}

async function stored(url) {
  const id = url.substring(url.lastIndexOf('/') + 1)
  if (verify.startsWith('file:')) {
    return readFile(join(verify.substring('file:'.length), `${id}.bin`))
  }
  if (verify.startsWith('s3:')) {
    const response = await fetch(`${verify.substring('s3:'.length)}${id}`)
    if (!response.ok) throw new Error(`stored object ${id}: HTTP ${response.status}`)
    return Buffer.from(await response.arrayBuffer())
  }
  throw new Error('--verify=file:<dir> or --verify=s3:<url-prefix> is required')
}

async function assertStored(url, expected) {
  const actual = await stored(url)
  if (actual.length !== expected.length || sha256(actual) !== sha256(expected)) {
    throw new Error(`stored bytes differ: expected ${expected.length} bytes, got ${actual.length}`)
  }
}

async function head(url) {
  return fetch(url, { method: 'HEAD', headers: { 'Tus-Resumable': '1.0.0' } })
}

function assert(condition, message) {
  if (!condition) throw new Error(message)
}

/** Counts requests by method, and remembers what was sent. */
function recorder() {
  const requests = []
  return {
    requests,
    count: (method) => requests.filter((r) => r.method === method).length,
    onBeforeRequest(req) {
      requests.push({ method: req.getMethod(), override: req.getHeader('X-HTTP-Method-Override') })
    },
  }
}

/**
 * HTTP stack whose first PATCH sends only `afterBytes`, stalls, and then has its connection torn down,
 * like a network drop in the middle of a request. (Progress events are throttled to one per 100 ms,
 * too coarse to cut a fast local transfer at a given byte, so the body itself is cut.)
 */
class DroppingHttpStack {
  constructor(afterBytes) {
    this.inner = new tus.DefaultHttpStack()
    this.afterBytes = afterBytes
    this.dropped = false
  }

  createRequest(method, url) {
    const request = this.inner.createRequest(method, url)
    if (method !== 'PATCH' || this.dropped) return request
    const send = request.send.bind(request)
    request.send = (body) => {
      if (this.dropped || !(body instanceof Uint8Array) || body.length <= this.afterBytes) return send(body)
      this.dropped = true
      const partial = new Readable({ read() {} }) // never ends: the request stays open after these bytes
      partial.push(body.subarray(0, this.afterBytes))
      const response = send(partial)
      setTimeout(() => request.abort(), 300)
      return response
    }
    return request
  }

  getName() {
    return 'DroppingHttpStack'
  }
}

/** In-memory URL storage, as the browser demo uses localStorage to find previous uploads. */
class MemoryUrlStorage {
  constructor() {
    this.entries = new Map()
  }

  async findAllUploads() {
    return [...this.entries.values()]
  }

  async findUploadsByFingerprint(fingerprint) {
    return [...this.entries.values()].filter((u) => u.urlStorageKey.startsWith(`${fingerprint}::`))
  }

  async removeUpload(key) {
    this.entries.delete(key)
  }

  async addUpload(fingerprint, upload) {
    const key = `${fingerprint}::${this.entries.size}`
    this.entries.set(key, { ...upload, urlStorageKey: key })
    return key
  }
}

// ------------------------------------------------------------------ scenarios

const scenarios = {
  async 'single request with metadata'() {
    const bytes = data(3 * MiB)
    const u = await upload(bytes)
    await assertStored(u.url, bytes)
    const response = await head(u.url)
    assert(response.headers.get('upload-metadata')?.includes('filename ZTJlLmJpbg=='), 'metadata not echoed')
    assert(response.headers.get('upload-offset') === String(bytes.length), 'offset != length')
  },

  async 'chunks of 1 MiB'() {
    const bytes = data(12 * MiB + 7)
    const r = recorder()
    const u = await upload(bytes, { chunkSize: MiB, onBeforeRequest: r.onBeforeRequest })
    assert(r.count('PATCH') === 13, `expected 13 PATCH requests, got ${r.count('PATCH')}`)
    await assertStored(u.url, bytes)
  },

  async 'chunks of 6 MiB (larger than an S3 part)'() {
    const bytes = data(20 * MiB)
    const u = await upload(bytes, { chunkSize: 6 * MiB })
    await assertStored(u.url, bytes)
  },

  async 'upload data during creation'() {
    const bytes = data(5 * MiB)
    const r = recorder()
    const u = await upload(bytes, { chunkSize: 2 * MiB, uploadDataDuringCreation: true, onBeforeRequest: r.onBeforeRequest })
    assert(r.count('POST') === 1 && r.count('PATCH') === 2, `expected POST + 2 PATCH, got ${JSON.stringify(r.requests)}`)
    await assertStored(u.url, bytes)
  },

  async 'parallel uploads x4, partials of 6 MiB (concatenation)'() {
    const bytes = data(24 * MiB)
    const u = await upload(bytes, { parallelUploads: 4 })
    await assertStored(u.url, bytes)
    const response = await head(u.url)
    assert(response.headers.get('upload-concat')?.startsWith('final;'), 'not a final upload')
  },

  async 'parallel uploads x3, small partials'() {
    const bytes = data(3 * MiB + 1)
    const u = await upload(bytes, { parallelUploads: 3 })
    await assertStored(u.url, bytes)
  },

  async 'parallel uploads with uneven boundaries'() {
    const bytes = data(13 * MiB)
    const boundaries = [
      { start: 0, end: 6 * MiB },
      { start: 6 * MiB, end: 6 * MiB + 10 },
      { start: 6 * MiB + 10, end: bytes.length },
    ]
    const u = await upload(bytes, { parallelUploads: 3, parallelUploadBoundaries: boundaries, chunkSize: 2 * MiB })
    await assertStored(u.url, bytes)
  },

  async 'deferred length from a stream'() {
    const bytes = data(4 * MiB + MiB / 2)
    const pieces = []
    for (let i = 0; i < bytes.length; i += 300 * 1024) pieces.push(bytes.subarray(i, i + 300 * 1024))
    const u = await upload(Readable.from(pieces), { uploadLengthDeferred: true, chunkSize: MiB })
    await assertStored(u.url, bytes)
  },

  async 'X-HTTP-Method-Override instead of PATCH'() {
    const bytes = data(2 * MiB + 3)
    const r = recorder()
    const u = await upload(bytes, { chunkSize: MiB, overridePatchMethod: true, onBeforeRequest: r.onBeforeRequest })
    assert(r.count('PATCH') === 0 && r.requests.some((q) => q.override === 'PATCH'), 'override not used')
    await assertStored(u.url, bytes)
  },

  async 'pause and resume by upload URL'() {
    const bytes = data(5 * MiB)
    const paused = await uploadUntil(bytes, MiB, { chunkSize: MiB })
    const offset = Number((await head(paused.url)).headers.get('upload-offset'))
    assert(offset === MiB, `expected offset ${MiB} after pause, got ${offset}`)
    const r = recorder()
    const resumed = await upload(bytes, { uploadUrl: paused.url, chunkSize: MiB, onBeforeRequest: r.onBeforeRequest })
    assert(resumed.url === paused.url, 'resume created a new upload')
    assert(r.count('POST') === 0 && r.count('PATCH') === 4, `resume sent ${JSON.stringify(r.requests)}`)
    await assertStored(resumed.url, bytes)
  },

  async 'resume a previous upload by fingerprint (like the demo)'() {
    const bytes = data(4 * MiB)
    const urlStorage = new MemoryUrlStorage()
    const fingerprint = async () => 'e2e-fingerprint'
    const options = { chunkSize: MiB, urlStorage, fingerprint, storeFingerprintForResuming: true }
    await uploadUntil(bytes, 2 * MiB, options)

    const u = await new Promise((resolve, reject) => {
      const second = new tus.Upload(bytes, { endpoint, retryDelays: [], ...options, onSuccess: () => resolve(second), onError: reject })
      second.findPreviousUploads().then((previous) => {
        assert(previous.length === 1, `expected one previous upload, found ${previous.length}`)
        second.resumeFromPreviousUpload(previous[0])
        second.start()
      }, reject)
    })
    await assertStored(u.url, bytes)
  },

  async 'connection dropped mid-request, client retries and resumes'() {
    const bytes = data(8 * MiB)
    const stack = new DroppingHttpStack(3 * MiB)
    const patchOffsets = []
    const statuses = []
    const u = await upload(bytes, {
      httpStack: stack,
      retryDelays: [100, 300, 1000, 2000],
      onBeforeRequest(req) {
        if (req.getMethod() === 'PATCH') patchOffsets.push(Number(req.getHeader('Upload-Offset')))
      },
      onAfterResponse(req, res) {
        statuses.push(`${req.getMethod()} ${res.getStatus()}`)
      },
    })
    assert(stack.dropped, 'the connection was never dropped')
    assert(statuses.some((s) => s.startsWith('HEAD 200')), `the client never asked for the offset: ${statuses}`)
    const resumedAt = patchOffsets[patchOffsets.length - 1]
    assert(resumedAt > 0, `the last PATCH started at ${resumedAt}: the upload restarted instead of resuming`)
    await assertStored(u.url, bytes)
    console.log(`      resumed at ${resumedAt} of ${bytes.length}; responses: ${statuses.join(', ')}`)
  },

  async 'terminate an upload'() {
    const bytes = data(3 * MiB)
    const paused = await uploadUntil(bytes, MiB, { chunkSize: MiB })
    await tus.Upload.terminate(paused.url, { retryDelays: [] })
    const status = (await head(paused.url)).status
    assert(status === 404 || status === 410, `expected 404/410 after termination, got ${status}`)
  },

  async 'empty file'() {
    const u = await upload(Buffer.alloc(0))
    await assertStored(u.url, Buffer.alloc(0))
  },

  async 'larger than Tus-Max-Size is refused'() {
    const options = await fetch(endpoint, { method: 'OPTIONS' })
    const advertised = Number(options.headers.get('tus-max-size'))
    assert(advertised === maxSize, `expected Tus-Max-Size ${maxSize}, got ${advertised}`)
    const error = await upload(data(maxSize + 1)).then(() => null, (e) => e)
    assert(error?.originalResponse?.getStatus() === 413, `expected 413, got ${error}`)
  },

  async 'one 40 MiB request (streaming, backpressure)'() {
    const bytes = data(40 * MiB)
    const u = await upload(bytes)
    await assertStored(u.url, bytes)
  },

  async 'five uploads at the same time'() {
    const files = Array.from({ length: 5 }, () => data(3 * MiB + 11))
    const uploads = await Promise.all(files.map((bytes) => upload(bytes, { chunkSize: MiB })))
    await Promise.all(uploads.map((u, i) => assertStored(u.url, files[i])))
  },
}

// ------------------------------------------------------------------ runner

const results = []
for (const [name, run] of Object.entries(scenarios)) {
  if (only && !only.test(name)) continue
  const started = Date.now()
  try {
    await run()
    results.push({ name, ok: true, ms: Date.now() - started })
    console.log(`  ✔ ${name} (${Date.now() - started} ms)`)
  } catch (error) {
    results.push({ name, ok: false, ms: Date.now() - started, error })
    console.log(`  ✘ ${name}: ${error?.message ?? error}`)
  }
}
const failed = results.filter((r) => !r.ok)
console.log(`${label}: ${results.length - failed.length}/${results.length} passed`)
process.exit(failed.length === 0 ? 0 : 1)
