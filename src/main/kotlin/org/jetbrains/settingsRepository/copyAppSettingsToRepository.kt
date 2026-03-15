// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
@file:Suppress("ReplaceGetOrSet")

package org.jetbrains.settingsRepository

import com.intellij.configurationStore.APP_CONFIG
import com.intellij.configurationStore.StateStorageManager
import com.intellij.configurationStore.getExportableComponentsMap
import com.intellij.configurationStore.getExportableItemsFromLocalStorage
import com.intellij.configurationStore.removeMacroIfStartsWith
import com.intellij.configurationStore.schemeManager.ROOT_CONFIG
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.impl.stores.stateStore
import com.intellij.util.containers.forEachGuaranteed
import com.intellij.util.io.directoryStreamIfExists
import org.jetbrains.annotations.VisibleForTesting
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes

/**
 * Plugin state files that are not part of IDEA's "roamable" configuration
 * but should be included in settings sync.
 */
internal val PLUGIN_STATE_FILES = listOf(
  "disabled_plugins.txt",   // list of disabled plugin IDs
)

/** Directory prefix used to store plugin state files in the repository */
internal const val PLUGIN_STATE_REPO_DIR = "_plugins"

@VisibleForTesting
fun copyLocalConfig(storageManager: StateStorageManager = ApplicationManager.getApplication()!!.stateStore.storageManager) {
  val streamProvider = storageManager.streamProvider.getInstanceOf(IcsManager.IcsStreamProvider::class.java) as IcsManager.IcsStreamProvider

  val fileToItems = getExportableItemsFromLocalStorage(getExportableComponentsMap(false), storageManager)
  fileToItems.keys.forEachGuaranteed { file ->
    var fileSpec: String
    try {
      val absolutePath = file.toAbsolutePath().invariantSeparatorsPathString
      fileSpec = normalizeFileSpec(storageManager, absolutePath)
      if (fileSpec == absolutePath) {
        // we have not experienced such a problem yet, but we are just aware
        val canonicalPath = file.toRealPath().invariantSeparatorsPathString
        if (canonicalPath != absolutePath) {
          fileSpec = normalizeFileSpec(storageManager, absolutePath)
        }
      }
    }
    catch (e: NoSuchFileException) {
      return@forEachGuaranteed
    }

    val roamingType = fileToItems.get(file)?.firstOrNull()?.roamingType ?: RoamingType.DEFAULT
    if (file.isRegularFile()) {
      val fileBytes = file.readBytes()
      streamProvider.doSave(fileSpec = fileSpec, content = fileBytes, roamingType = roamingType)
    }
    else {
      saveDirectory(parent = file, parentFileSpec = fileSpec, roamingType = roamingType, streamProvider = streamProvider)
    }
  }

  // Also copy plugin state files (not roamable, so not handled by StreamProvider)
  copyPluginStateFiles(icsManager.repositoryManager)
}

/**
 * Copy plugin state files from IDEA config directory to the repository.
 * These files are not part of the roamable configuration, so they must be handled separately.
 */
internal fun copyPluginStateFiles(repositoryManager: RepositoryManager) {
  val configDir = PathManager.getConfigDir()
  for (fileName in PLUGIN_STATE_FILES) {
    val file = configDir.resolve(fileName)
    if (Files.exists(file) && file.isRegularFile()) {
      try {
        val content = file.readBytes()
        val repoPath = "$PLUGIN_STATE_REPO_DIR/$fileName"
        val written = repositoryManager.write(repoPath, content)
        LOG.warn("copyPluginStateFiles: $fileName -> $repoPath, written=$written, size=${content.size}")
      }
      catch (e: Exception) {
        LOG.error("Failed to copy plugin state file $fileName", e)
      }
    }
    else {
      LOG.warn("copyPluginStateFiles: $fileName not found at $configDir")
    }
  }
}

/**
 * Restore plugin state files from the repository to IDEA config directory.
 * Called during Overwrite Local to apply remote plugin state.
 */
internal fun restorePluginStateFiles(repositoryManager: RepositoryManager) {
  val configDir = PathManager.getConfigDir()
  for (fileName in PLUGIN_STATE_FILES) {
    val repoPath = "$PLUGIN_STATE_REPO_DIR/$fileName"
    repositoryManager.read(repoPath) { inputStream ->
      if (inputStream != null) {
        try {
          val content = inputStream.readBytes()
          val targetFile = configDir.resolve(fileName)
          Files.write(targetFile, content)
          LOG.warn("restorePluginStateFiles: $repoPath -> $targetFile, size=${content.size}")
        }
        catch (e: Exception) {
          LOG.error("Failed to restore plugin state file $fileName", e)
        }
      }
      else {
        LOG.warn("restorePluginStateFiles: $repoPath not found in repository")
      }
    }
  }
}

private fun normalizeFileSpec(storageManager: StateStorageManager, absolutePath: String): String {
  return removeMacroIfStartsWith(removeMacroIfStartsWith(storageManager.collapseMacro(absolutePath), ROOT_CONFIG), APP_CONFIG)
}

private fun saveDirectory(parent: Path, parentFileSpec: String, roamingType: RoamingType, streamProvider: IcsManager.IcsStreamProvider) {
  parent.directoryStreamIfExists {
    for (file in it) {
      val childFileSpec = "$parentFileSpec/${file.fileName}"
      if (file.isRegularFile()) {
        val fileBytes = Files.readAllBytes(file)
        streamProvider.doSave(fileSpec = childFileSpec, content = fileBytes, roamingType = roamingType)
      }
      else {
        saveDirectory(parent = file, parentFileSpec = childFileSpec, roamingType = roamingType, streamProvider = streamProvider)
      }
    }
  }
}
