// A basic version of tus-js-client's browser demo, against this example's /files endpoint.
const fileInput = document.querySelector('#file')
const toggle = document.querySelector('#toggle')
const bar = document.querySelector('#bar')
const status = document.querySelector('#status')
const list = document.querySelector('#uploads')

let upload = null
let running = false

function formatBytes(bytes) {
  if (bytes < 1024) return `${bytes} B`
  const units = ['KiB', 'MiB', 'GiB', 'TiB']
  let value = bytes
  let unit = -1
  do {
    value /= 1024
    unit++
  } while (value >= 1024 && unit < units.length - 1)
  return `${value.toFixed(1)} ${units[unit]}`
}

function numberOption(id, fallback) {
  const value = Number.parseInt(document.querySelector(id).value, 10)
  return Number.isNaN(value) ? fallback : value
}

function setRunning(value) {
  running = value
  toggle.textContent = value ? 'pause upload' : upload ? 'resume upload' : 'start upload'
}

function reset() {
  upload = null
  fileInput.value = ''
  toggle.disabled = true
  setRunning(false)
}

function chooseResume(previous) {
  if (previous.length === 0) return null
  const lines = previous.map((p, i) => `[${i}] started ${new Date(p.creationTime).toLocaleString()}`)
  const answer = window.prompt(
    `This file was uploaded before:\n\n${lines.join('\n')}\n\nNumber to resume, or Cancel to start over:`,
    '0',
  )
  const index = Number.parseInt(answer, 10)
  return Number.isNaN(index) ? null : previous[index] ?? null
}

async function start() {
  const file = fileInput.files[0]
  if (!file) return

  upload = new tus.Upload(file, {
    endpoint: document.querySelector('#endpoint').value,
    chunkSize: numberOption('#chunk-size', Number.POSITIVE_INFINITY),
    parallelUploads: numberOption('#parallel', 1),
    uploadDataDuringCreation: document.querySelector('#with-creation').checked,
    retryDelays: [0, 1000, 3000, 5000],
    metadata: { filename: file.name, filetype: file.type || 'application/octet-stream' },
    onProgress(sent, total) {
      const percent = total ? (sent / total) * 100 : 0
      bar.style.width = `${percent}%`
      status.textContent = `${formatBytes(sent)} of ${formatBytes(total)} (${percent.toFixed(1)}%)`
    },
    onSuccess() {
      const item = document.createElement('li')
      item.innerHTML = `<strong></strong> (${formatBytes(file.size)}) <code></code>`
      item.querySelector('strong').textContent = file.name
      item.querySelector('code').textContent = upload.url
      list.prepend(item)
      status.textContent = `Finished ${file.name}.`
      reset()
    },
    onError(error) {
      status.textContent = `Failed: ${error.message ?? error}`
      setRunning(false)
    },
  })

  const previous = await upload.findPreviousUploads()
  const resume = chooseResume(previous)
  if (resume) upload.resumeFromPreviousUpload(resume)
  upload.start()
  setRunning(true)
}

fileInput.addEventListener('change', () => {
  if (upload && running) upload.abort()
  upload = null
  bar.style.width = '0'
  toggle.disabled = !fileInput.files.length
  setRunning(false)
  status.textContent = fileInput.files.length ? `Ready: ${fileInput.files[0].name}` : 'Choose a file.'
})

toggle.addEventListener('click', () => {
  if (!upload) {
    start()
  } else if (running) {
    upload.abort() // pause: the upload stays on the server
    setRunning(false)
    status.textContent += ' (paused)'
  } else {
    upload.start()
    setRunning(true)
  }
})

if (!tus.isSupported) {
  status.textContent = 'This browser does not support tus uploads.'
}
