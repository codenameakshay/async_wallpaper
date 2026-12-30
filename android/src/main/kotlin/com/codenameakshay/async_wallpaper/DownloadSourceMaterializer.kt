package com.codenameakshay.async_wallpaper

import java.io.File

/** Copies a download into a temporary file while guaranteeing its response stream is closed. */
internal object DownloadSourceMaterializer {
  fun materialize(
    source: BoundedSourceOpener.OpenedSource,
    createTemporaryFile: () -> File,
  ): File {
    var temporaryFile: File? = null
    try {
      return source.use { opened ->
        createTemporaryFile().also { file ->
          temporaryFile = file
          val buffer = IoBufferPool.acquire()
          try {
            file.outputStream().use { output ->
              while (true) {
                val read = opened.input.read(buffer)
                if (read < 0) break
                if (read > 0) output.write(buffer, 0, read)
              }
            }
          } finally {
            IoBufferPool.release(buffer)
          }
        }
      }
    } catch (error: Throwable) {
      temporaryFile?.delete()
      throw error
    }
  }
}
