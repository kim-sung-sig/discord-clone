'use strict'

const assert = require('node:assert/strict')
const { once } = require('node:events')
const { createReadStream } = require('node:fs')
const { mkdir, mkdtemp, readFile, rm, writeFile } = require('node:fs/promises')
const { tmpdir } = require('node:os')
const { dirname, join } = require('node:path')
const { pipeline } = require('node:stream/promises')
const { test } = require('node:test')

test('node-pre-gyp can package and extract through the tar 8 compatibility API', async (t) => {
  const parent = dirname(require.resolve('@mapbox/node-pre-gyp/package.json'))
  const tar = require(require.resolve('tar', { paths: [parent] }))
  const sandbox = await mkdtemp(join(tmpdir(), 'node-pre-gyp-tar-'))
  t.after(() => rm(sandbox, { recursive: true, force: true }))

  const source = join(sandbox, 'package')
  const streamed = join(sandbox, 'streamed')
  const fromFile = join(sandbox, 'from-file')
  const archive = join(sandbox, 'sample.tar.gz')
  await Promise.all([source, streamed, fromFile].map((folder) => mkdir(folder)))
  await writeFile(join(source, 'addon.node'), 'sample addon')

  await new Promise((resolve, reject) => {
    tar.create({ cwd: sandbox, file: archive, gzip: true }, ['package/addon.node'], (error) => {
      if (error) reject(error)
      else resolve()
    })
  })
  const entries = []
  const sink = tar.extract({
    cwd: streamed,
    strip: 1,
    onentry: (entry) => entries.push(entry.path),
  })
  const closed = once(sink, 'close')
  await pipeline(createReadStream(archive), sink)
  await closed
  await tar.extract({ file: archive, cwd: fromFile, strip: 1 })

  assert.equal(entries.length, 1)
  assert.equal(await readFile(join(streamed, 'addon.node'), 'utf8'), 'sample addon')
  assert.equal(await readFile(join(fromFile, 'addon.node'), 'utf8'), 'sample addon')

  const failureEvents = []
  const failingSink = tar.extract({ cwd: join(sandbox, 'missing') })
  failingSink.on('error', () => failureEvents.push('error'))
  failingSink.on('close', () => failureEvents.push('close'))
  await assert.rejects(pipeline(createReadStream(archive), failingSink))
  await new Promise((resolve) => setImmediate(resolve))
  assert.deepEqual(failureEvents, ['error'])
})
