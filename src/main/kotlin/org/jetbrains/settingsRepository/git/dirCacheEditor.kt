// Copyright 2000-2023 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package org.jetbrains.settingsRepository.git

import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.util.io.FileUtil
import com.intellij.util.io.deleteWithParentsIfEmpty
import com.intellij.util.io.toByteArray
import org.eclipse.jgit.dircache.DirCache
import org.eclipse.jgit.dircache.DirCacheEditor
import org.eclipse.jgit.dircache.DirCacheEntry
import org.eclipse.jgit.internal.JGitText
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.Repository
import java.io.File
import java.io.FileInputStream
import java.time.Instant
import kotlin.io.path.exists

interface PathEdit {
  val path: ByteArray
  fun apply(entry: DirCacheEntry, repository: Repository)
}

abstract class PathEditBase(final override val path: ByteArray) : PathEdit

private fun encodePath(path: String): ByteArray {
  val bytes = Charsets.UTF_8.encode(path).toByteArray()
  if (SystemInfo.isWindows) {
    for (i in bytes.indices) {
      if (bytes[i].toInt().toChar() == '\\') {
        bytes[i] = '/'.code.toByte()
      }
    }
  }
  return bytes
}

class AddFile(private val pathString: String) : PathEditBase(encodePath(pathString)) {
  override fun apply(entry: DirCacheEntry, repository: Repository) {
    val file = File(repository.workTree, pathString)
    entry.fileMode = FileMode.REGULAR_FILE
    val length = file.length()
    entry.setLength(length)
    entry.setLastModified(Instant.ofEpochMilli(file.lastModified()))
    val input = FileInputStream(file)
    val inserter = repository.newObjectInserter()
    try {
      entry.setObjectId(inserter.insert(Constants.OBJ_BLOB, length, input))
      inserter.flush()
    }
    finally {
      inserter.close()
      input.close()
    }
  }
}

class AddLoadedFile(path: String, private val content: ByteArray, private val lastModified: Long = System.currentTimeMillis()) : PathEditBase(encodePath(path)) {
  override fun apply(entry: DirCacheEntry, repository: Repository) {
    entry.fileMode = FileMode.REGULAR_FILE
    entry.setLength(content.size.toLong())
    entry.setLastModified(Instant.ofEpochMilli(lastModified))
    val inserter = repository.newObjectInserter()
    inserter.use {
      entry.setObjectId(it.insert(Constants.OBJ_BLOB, content))
      it.flush()
    }
  }
}

fun DeleteFile(path: String): DeleteFile = DeleteFile(encodePath(path))

class DeleteFile(path: ByteArray) : PathEditBase(path) {
  override fun apply(entry: DirCacheEntry, repository: Repository) = throw UnsupportedOperationException(JGitText.get().noApplyInDelete)
}

class DeleteDirectory(entryPath: String) : PathEditBase(
  encodePath(if (entryPath.endsWith('/') || entryPath.isEmpty()) entryPath else "$entryPath/")) {
  override fun apply(entry: DirCacheEntry, repository: Repository) = throw UnsupportedOperationException(JGitText.get().noApplyInDelete)
}

fun Repository.edit(edit: PathEdit) {
  edit(listOf(edit))
}

/**
 * Apply edits to the dir cache using JGit's public DirCacheEditor API.
 * Note: editor.commit() handles unlocking internally, so we only unlock on exception.
 */
fun Repository.edit(edits: List<PathEdit>) {
  if (edits.isEmpty()) return

  val dirCache = lockDirCache()
  var committed = false
  try {
    val editor = dirCache.editor()
    for (edit in edits) {
      val pathStr = String(edit.path, Charsets.UTF_8)
      when (edit) {
        is DeleteFile -> editor.add(DirCacheEditor.DeletePath(pathStr))
        is DeleteDirectory -> editor.add(DirCacheEditor.DeleteTree(pathStr))
        else -> editor.add(object : DirCacheEditor.PathEdit(pathStr) {
          override fun apply(ent: DirCacheEntry) {
            edit.apply(ent, this@edit)
          }
        })
      }
    }
    editor.commit() // commit() calls unlock() internally
    committed = true
  }
  finally {
    if (!committed) {
      dirCache.unlock()
    }
  }
}

fun Repository.deleteAllFiles(deletedSet: MutableSet<String>? = null, fromWorkingTree: Boolean = true) {
  val dirCache = lockDirCache()
  try {
    if (deletedSet != null) {
      for (i in 0 until dirCache.entryCount) {
        val entry = dirCache.getEntry(i)
        if (entry.fileMode == FileMode.REGULAR_FILE) {
          deletedSet.add(entry.pathString)
        }
      }
    }
    // clear all entries by building an empty cache; builder.commit() handles unlock
    val builder = dirCache.builder()
    builder.commit()
  }
  catch (e: Exception) {
    dirCache.unlock()
    throw e
  }

  if (fromWorkingTree) {
    val files = workTree.listFiles { file -> file.name != Constants.DOT_GIT }
    if (files != null) {
      for (file in files) {
        FileUtil.delete(file)
      }
    }
  }
}

fun Repository.writePath(path: String, bytes: ByteArray) {
  edit(AddLoadedFile(path, bytes))
  FileUtil.writeToFile(File(workTree, path), bytes)
}

fun Repository.deletePath(path: String, isFile: Boolean = true, fromWorkingTree: Boolean = true) {
  edit(if (isFile) DeleteFile(path) else DeleteDirectory(path))

  if (fromWorkingTree) {
    val workTree = workTree.toPath()
    val ioFile = workTree.resolve(path)
    if (ioFile.exists()) {
      ioFile.deleteWithParentsIfEmpty(workTree, isFile)
    }
  }
}
