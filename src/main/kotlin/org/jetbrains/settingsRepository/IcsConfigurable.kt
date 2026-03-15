// Copyright 2000-2024 JetBrains s.r.o. and contributors. Use of this source code is governed by the Apache 2.0 license.
package org.jetbrains.settingsRepository

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.ComponentManagerEx
import com.intellij.openapi.options.BoundSearchableConfigurable
import com.intellij.openapi.progress.runBlockingModalWithRawProgressReporter
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.SystemInfo
import com.intellij.platform.ide.progress.ModalTaskOwner
import com.intellij.platform.util.coroutines.childScope
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.LabelPosition
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.text.nullize
import kotlinx.coroutines.cancel
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.Constants
import org.jetbrains.settingsRepository.git.GitRepositoryManager
import javax.swing.DefaultComboBoxModel
import javax.swing.JComboBox
import javax.swing.JTextField

internal class IcsConfigurable : BoundSearchableConfigurable(icsMessage("ics.settings"), "reference.settings.ics", "ics"),
                                 Disposable {
  private val coroutineScope = (ApplicationManager.getApplication() as ComponentManagerEx).getCoroutineScope().childScope()

  private val icsManager = if (ApplicationManager.getApplication().isUnitTestMode) {
    IcsManager(PathManager.getConfigDir().resolve("settingsRepository"), coroutineScope)
  }
  else {
    org.jetbrains.settingsRepository.icsManager
  }

  private val settings = if (ApplicationManager.getApplication().isUnitTestMode) IcsSettings() else icsManager.settings
  private val readOnlySourcesEditor = createReadOnlySourcesEditor()

  private var savedUrl: String = ""
  private var savedBranch: String = ""

  private fun getConfiguredBranch(): String {
    return (icsManager.repositoryManager as? GitRepositoryManager)?.getConfiguredBranch() ?: ""
  }

  override fun dispose() {
    icsManager.autoSyncManager.enabled = true
    coroutineScope.cancel()
  }

  override fun reset() {
    super.reset()
    icsManager.autoSyncManager.enabled = false
    readOnlySourcesEditor.reset(settings)
  }

  override fun isModified(): Boolean {
    return super.isModified() || readOnlySourcesEditor.isModified(settings)
  }

  override fun apply() {
    super.apply()
    if (readOnlySourcesEditor.isModified(settings)) {
      readOnlySourcesEditor.apply(settings)
    }
    saveSettings(settings, icsManager.settingsFile)
  }

  override fun createPanel(): DialogPanel {
    val urlField = JTextField(icsManager.repositoryManager.getUpstream() ?: "")
    val branchModel = DefaultComboBoxModel<String>()
    val branchCombo = JComboBox(branchModel)

    savedUrl = urlField.text
    savedBranch = getConfiguredBranch()

    // pre-populate current branch
    if (savedBranch.isNotEmpty()) {
      branchModel.addElement(savedBranch)
      branchModel.selectedItem = savedBranch
    }

    return panel {
      row(IcsBundle.message("settings.url.label")) {
        cell(urlField).align(AlignX.FILL)
      }

      row(IcsBundle.message("settings.branch.label")) {
        cell(branchCombo).align(AlignX.FILL)
        button(IcsBundle.message("settings.branch.fetch.button")) {
          fetchBranches(urlField, branchModel)
        }
      }

      row {
        var syncTypes = SyncType.values()
        if (SystemInfo.isMac) syncTypes = syncTypes.reversedArray()
        for (syncType in syncTypes) {
          button(icsMessage(syncType.messageKey)) {
            val url = urlField.text.nullize(true)
            val branch = (branchCombo.selectedItem as? String).nullize(true)
            val error = validateUrl(url, null)
              ?: doSync(
                icsManager = icsManager,
                project = null,
                syncType = syncType,
                url = url!!,
                branch = branch,
                owner = ModalTaskOwner.guess()
              )
            if (error != null) {
              Messages.showErrorDialog(urlField, error, icsMessage("settings.panel.title"))
            }
            else {
              savedUrl = urlField.text
              savedBranch = (branchCombo.selectedItem as? String) ?: ""
            }
          }
        }
      }

      row {
        checkBox(IcsBundle.message("settings.auto.sync.checkbox"))
          .comment(IcsBundle.message("settings.auto.sync.comment"))
          .bindSelected(settings::autoSync)
      }
      row {
        checkBox(IcsBundle.message("settings.include.hostname.into.commit.message.checkbox"))
          .bindSelected(settings::includeHostIntoCommitMessage)
      }
      row {
        cell(readOnlySourcesEditor.component)
          .align(Align.FILL)
          .label(IcsBundle.message("settings.read.only.sources.table.header"), LabelPosition.TOP)
      }.resizableRow()

      onIsModified {
        urlField.text != savedUrl || (branchCombo.selectedItem as? String ?: "") != savedBranch
      }
      onApply {
        val url = urlField.text.nullize(true)
        val branch = (branchCombo.selectedItem as? String).nullize(true)
        if (url != null) {
          icsManager.switchRepositoryIfNeeded(url, branch)
          icsManager.repositoryManager.createRepositoryIfNeeded()
          icsManager.repositoryManager.setUpstream(url, branch)
          icsManager.isRepositoryActive = icsManager.repositoryManager.isRepositoryExists()
        }
        savedUrl = urlField.text
        savedBranch = (branchCombo.selectedItem as? String) ?: ""
      }
      onReset {
        urlField.text = icsManager.repositoryManager.getUpstream() ?: ""
        savedUrl = urlField.text
        val currentBranch = getConfiguredBranch()
        branchModel.removeAllElements()
        if (currentBranch.isNotEmpty()) {
          branchModel.addElement(currentBranch)
          branchModel.selectedItem = currentBranch
        }
        savedBranch = currentBranch
      }
    }
  }

  private fun fetchBranches(urlField: JTextField, branchModel: DefaultComboBoxModel<String>) {
    val url = urlField.text.nullize(true)
    if (url == null) {
      Messages.showErrorDialog(urlField, IcsBundle.message("dialog.error.message.url.empty"), icsMessage("settings.panel.title"))
      return
    }
    try {
      val refs = runBlockingModalWithRawProgressReporter(ModalTaskOwner.guess(), IcsBundle.message("settings.branch.fetching.progress")) {
        org.jetbrains.settingsRepository.git.ensureSshSessionFactory()
        Git.lsRemoteRepository()
          .setRemote(url)
          .setHeads(true)
          .setTags(false)
          .callAsMap()
      }
      val branches = refs.keys
        .filter { it.startsWith(Constants.R_HEADS) }
        .map { it.removePrefix(Constants.R_HEADS) }
        .sorted()

      val previousSelection = branchModel.selectedItem as? String
      branchModel.removeAllElements()
      if (branches.isEmpty()) {
        Messages.showInfoMessage(urlField, IcsBundle.message("settings.branch.no.branches"), icsMessage("settings.panel.title"))
      }
      else {
        branches.forEach { branchModel.addElement(it) }
        // keep previous selection if still valid, otherwise prefer master/main
        val selected = when {
          previousSelection != null && previousSelection in branches -> previousSelection
          else -> branches.firstOrNull { it == Constants.MASTER || it == "main" } ?: branches.first()
        }
        branchModel.selectedItem = selected
      }
    }
    catch (e: Exception) {
      Messages.showErrorDialog(urlField, e.message ?: IcsBundle.message("sync.internal.error"), icsMessage("settings.panel.title"))
    }
  }
}
