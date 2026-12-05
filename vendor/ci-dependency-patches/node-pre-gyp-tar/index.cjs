'use strict'

const { PassThrough, Readable, Writable } = require('node:stream')
const tar = require('tar')

// node-pre-gyp 2.0.3 still expects a Node writable when no archive file is supplied.
function extract(options) {
  if (options.file) return tar.extract(options)

  const input = new PassThrough()
  const extraction = tar.extract({ ...options, input: Readable.toWeb(input) })
  const output = new Writable({
    emitClose: false,
    write(chunk, encoding, callback) {
      input.write(chunk, encoding, callback)
    },
    final(callback) {
      input.end()
      extraction.then(() => callback(), callback)
    },
    destroy(error, callback) {
      input.destroy()
      callback(error)
    },
  })
  // node-pre-gyp treats close as success and error as a separate outcome.
  output.once('finish', () => queueMicrotask(() => output.emit('close')))
  extraction.catch((error) => output.destroy(error))
  return output
}

function create(options, files, callback) {
  tar.create(options, files).then(() => callback(), callback)
}

module.exports = { create, extract }
