// Copyright 2000-2021 JetBrains s.r.o. Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
@file:Suppress("ReplaceGetOrSet")

package org.jetbrains.settingsRepository.git

import com.intellij.openapi.diagnostic.debug
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.text.StringUtil
import com.intellij.util.text.nullize
import org.eclipse.jgit.dircache.DirCacheCheckout
import org.eclipse.jgit.errors.TransportException
import org.eclipse.jgit.internal.JGitText
import org.eclipse.jgit.internal.transport.sshd.agent.ConnectorFactoryProvider
import org.eclipse.jgit.lib.BranchConfig
import org.eclipse.jgit.lib.Config
import org.eclipse.jgit.lib.ConfigConstants
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.IndexDiff
import org.eclipse.jgit.lib.NullProgressMonitor
import org.eclipse.jgit.lib.ObjectReader
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.lib.Ref
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.lib.StoredConfig
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.revwalk.RevSort
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.revwalk.filter.RevFilter
import org.eclipse.jgit.storage.file.FileRepositoryBuilder
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.FetchResult
import org.eclipse.jgit.transport.RemoteConfig
import org.eclipse.jgit.transport.SshSessionFactory
import org.eclipse.jgit.transport.Transport
import org.eclipse.jgit.transport.sshd.SshdSessionFactory
import org.eclipse.jgit.transport.sshd.agent.ConnectorFactory
import org.eclipse.jgit.treewalk.FileTreeIterator
import org.eclipse.jgit.treewalk.TreeWalk
import org.jetbrains.annotations.NonNls
import org.jetbrains.settingsRepository.AuthenticationException
import org.jetbrains.settingsRepository.IcsCredentialsStore
import org.jetbrains.settingsRepository.LOG
import java.io.InputStream
import java.nio.file.Path

internal fun wrapIfNeedAndReThrow(e: TransportException) {
  if (e is org.eclipse.jgit.errors.NoRemoteRepositoryException) {
    throw org.jetbrains.settingsRepository.NoRemoteRepositoryException(e)
  }

  val message = e.message ?: ""
  when {
    message.contains("not authorized", ignoreCase = true) ||
    message.contains("not permitted", ignoreCase = true) ||
    message.contains("cannot resolve", ignoreCase = true) && message.contains("repo", ignoreCase = true) -> {
      throw org.jetbrains.settingsRepository.NoRemoteRepositoryException(e)
    }
    isAuthFailedMessage(message) -> throw AuthenticationException(e)
    message.contains("cancelled", ignoreCase = true) || message == "Download cancelled" -> throw ProcessCanceledException()
    else -> throw e
  }
}

private fun isAuthFailedMessage(message: String): Boolean {
  return message.contains(JGitText.get().notAuthorized) || message.contains("Auth cancel") || message.contains("Auth fail") ||
         message.contains(": reject HostKey:") /* JSch */
}

internal fun ensureSshSessionFactory() {
  try {
    var connectorFactoryInstance: ConnectorFactory? = ConnectorFactoryProvider.getDefaultFactory()
    if (connectorFactoryInstance == null) {
      connectorFactoryInstance = org.eclipse.jgit.internal.transport.sshd.agent.connector.Factory()
      ConnectorFactoryProvider.setDefaultFactory(connectorFactoryInstance)
    }
  }
  catch (e: Exception) {
    LOG.warn("SSH agent connector not available: ${e.message}")
  }

  var sessionFactoryInstance = SshSessionFactory.getInstance()
  if (sessionFactoryInstance == null || sessionFactoryInstance !is SshdSessionFactory) {
    val sshDir = java.nio.file.Path.of(System.getProperty("user.home"), ".ssh").toFile()
    sessionFactoryInstance = object : SshdSessionFactory() {
      override fun getSshDirectory(): java.io.File = sshDir

      override fun getServerKeyDatabase(homeDir: java.io.File, sshDir: java.io.File): org.eclipse.jgit.transport.sshd.ServerKeyDatabase {
        return object : org.eclipse.jgit.transport.sshd.ServerKeyDatabase {
          override fun lookup(connectAddress: String,
                              remoteAddress: java.net.InetSocketAddress,
                              config: org.eclipse.jgit.transport.sshd.ServerKeyDatabase.Configuration): List<java.security.PublicKey> {
            return emptyList()
          }

          override fun accept(connectAddress: String,
                              remoteAddress: java.net.InetSocketAddress,
                              serverKey: java.security.PublicKey,
                              config: org.eclipse.jgit.transport.sshd.ServerKeyDatabase.Configuration,
                              provider: org.eclipse.jgit.transport.CredentialsProvider?): Boolean {
            return true
          }
        }
      }
    }
    SshSessionFactory.setInstance(sessionFactoryInstance)
  }
}

fun Repository.fetch(remoteConfig: RemoteConfig,
                     credentialsProvider: CredentialsProvider? = null,
                     progressMonitor: ProgressMonitor? = null): FetchResult? {
  ensureSshSessionFactory()
  try {
    Transport.open(this, remoteConfig).use { transport ->
      transport.credentialsProvider = credentialsProvider
      transport.isRemoveDeletedRefs = true
      return transport.fetch(progressMonitor ?: NullProgressMonitor.INSTANCE, null)
    }
  }
  catch (e: TransportException) {
    if (e.message?.startsWith("Remote does not have ") == true) {
      LOG.warn(e.message)
      // "Remote does not have refs/heads/master available for fetch." - remote repository is not initialized
      return null
    }

    wrapIfNeedAndReThrow(e)
    return null
  }
}

fun Repository.disableAutoCrLf(): Repository {
  val config = config
  config.setString(ConfigConstants.CONFIG_CORE_SECTION, null, ConfigConstants.CONFIG_KEY_AUTOCRLF, ConfigConstants.CONFIG_KEY_FALSE)
  config.save()
  return this
}

fun Repository.commit(@NonNls message: String? = null,
                      @NonNls reflogComment: String? = null,
                      author: PersonIdent? = null,
                      committer: PersonIdent? = null): RevCommit {
  val git = org.eclipse.jgit.api.Git(this)
  val commitCommand = git.commit().setAuthor(author).setCommitter(committer)
  if (message != null) {
    commitCommand.setMessage(message)
  }
  if (reflogComment != null) {
    commitCommand.setReflogComment(reflogComment)
  }
  return commitCommand.call()
}

fun Repository.resetHard(): DirCacheCheckout {
  val head = resolve(Constants.HEAD) ?: throw IllegalStateException("Cannot resolve HEAD")
  val headCommit = RevWalk(this).use { it.parseCommit(head) }
  val dirCacheCheckout = DirCacheCheckout(this, lockDirCache(), headCommit.tree)
  dirCacheCheckout.setFailOnConflict(false)
  dirCacheCheckout.checkout()
  // update HEAD ref
  val refUpdate = updateRef(Constants.HEAD, true)
  refUpdate.setNewObjectId(head)
  refUpdate.forceUpdate()
  return dirCacheCheckout
}

fun Config.getRemoteBranchFullName(): String {
  val name = getString(ConfigConstants.CONFIG_BRANCH_SECTION, Constants.MASTER, ConfigConstants.CONFIG_KEY_MERGE)
  if (StringUtil.isEmpty(name)) {
    throw IllegalStateException("branch.master.merge refspec must be specified")
  }
  return name!!
}

val Repository.upstream: String?
  get() = config.getString(ConfigConstants.CONFIG_REMOTE_SECTION, Constants.DEFAULT_REMOTE_NAME, ConfigConstants.CONFIG_KEY_URL).nullize()

fun Repository.setUpstream(url: String?, remoteBranchName: String): StoredConfig {
  // our local branch named 'master' in any case
  val localBranchName = Constants.MASTER

  val config = config
  val remoteName = Constants.DEFAULT_REMOTE_NAME
  if (url.isNullOrEmpty()) {
    LOG.debug("Unset remote")
    config.unsetSection(ConfigConstants.CONFIG_REMOTE_SECTION, remoteName)
    config.unsetSection(ConfigConstants.CONFIG_BRANCH_SECTION, localBranchName)
  }
  else {
    LOG.debug("Set remote $url")
    config.setString(ConfigConstants.CONFIG_REMOTE_SECTION, remoteName, ConfigConstants.CONFIG_KEY_URL, url)
    // http://git-scm.com/book/en/Git-Internals-The-Refspec
    config.setString(ConfigConstants.CONFIG_REMOTE_SECTION, remoteName, ConfigConstants.CONFIG_FETCH_SECTION,
                     '+' + Constants.R_HEADS + remoteBranchName + ':' + Constants.R_REMOTES + remoteName + '/' + remoteBranchName)
    // set push refspec: local master -> remote branch
    config.setString(ConfigConstants.CONFIG_REMOTE_SECTION, remoteName, "push",
                     Constants.R_HEADS + localBranchName + ':' + Constants.R_HEADS + remoteBranchName)

    config.setString(ConfigConstants.CONFIG_BRANCH_SECTION, localBranchName, ConfigConstants.CONFIG_KEY_REMOTE, remoteName)
    config.setString(ConfigConstants.CONFIG_BRANCH_SECTION, localBranchName, ConfigConstants.CONFIG_KEY_MERGE,
                     Constants.R_HEADS + remoteBranchName)
  }
  config.save()
  return config
}

fun Repository.computeIndexDiff(): IndexDiff {
  val workingTreeIterator = FileTreeIterator(this)
  try {
    return IndexDiff(this, Constants.HEAD, workingTreeIterator)
  }
  finally {
    workingTreeIterator.reset()
  }
}

// https://stackoverflow.com/questions/18726037/what-determines-default-branch-after-git-clone
// https://stackoverflow.com/questions/50481123/get-the-default-branch-of-a-remote-repository-with-jgit
fun cloneBare(uri: String,
              dir: Path,
              credentialsStore: Lazy<IcsCredentialsStore>? = null,
              progressMonitor: ProgressMonitor = NullProgressMonitor.INSTANCE): Repository {
  val repository = createBareRepository(dir)
  val credentialsProvider = if (credentialsStore == null) null else JGitCredentialsProvider(credentialsStore, repository)

  val config = repository.setUpstream(uri, getDefaultBranch(uri, credentialsProvider) ?: Constants.MASTER)
  val remoteConfig = RemoteConfig(config, Constants.DEFAULT_REMOTE_NAME)

  val result = repository.fetch(remoteConfig, credentialsProvider, progressMonitor) ?: return repository
  var head = findBranchToCheckout(result)
  if (head == null) {
    val branch = Constants.HEAD
    head = result.getAdvertisedRef(branch) ?: result.getAdvertisedRef(Constants.R_HEADS + branch) ?: result.getAdvertisedRef(
      Constants.R_TAGS + branch)
  }

  if (head == null || head.objectId == null) {
    return repository
  }

  if (head.name.startsWith(Constants.R_HEADS)) {
    val newHead = repository.updateRef(Constants.HEAD)
    newHead.disableRefLog()
    newHead.link(head.name)
    val branchName = Repository.shortenRefName(head.name)
    config.setString(ConfigConstants.CONFIG_BRANCH_SECTION, branchName, ConfigConstants.CONFIG_KEY_REMOTE, Constants.DEFAULT_REMOTE_NAME)
    config.setString(ConfigConstants.CONFIG_BRANCH_SECTION, branchName, ConfigConstants.CONFIG_KEY_MERGE, head.name)
    val autoSetupRebase = config.getString(ConfigConstants.CONFIG_BRANCH_SECTION, null, ConfigConstants.CONFIG_KEY_AUTOSETUPREBASE)
    if (ConfigConstants.CONFIG_KEY_ALWAYS == autoSetupRebase || ConfigConstants.CONFIG_KEY_REMOTE == autoSetupRebase) {
      config.setBoolean(ConfigConstants.CONFIG_BRANCH_SECTION, branchName, ConfigConstants.CONFIG_KEY_REBASE, true)
    }
    config.save()
  }

  val commit = RevWalk(repository).use { it.parseCommit(head.objectId) }
  val u = repository.updateRef(Constants.HEAD, !head.name.startsWith(Constants.R_HEADS))
  u.setNewObjectId(commit.id)
  u.forceUpdate()
  return repository
}

private fun getDefaultBranch(uri: String, credentialsProvider: JGitCredentialsProvider?): String? {
  val remoteRefs = org.eclipse.jgit.api.Git.lsRemoteRepository()
    .setRemote(uri)
    .setTags(false)
    .setCredentialsProvider(credentialsProvider)
    .callAsMap()

  val remoteHeadRef = remoteRefs.get(Constants.HEAD)
  if (remoteHeadRef != null) {
    for ((refName, ref) in remoteRefs) {
      if (ref !== remoteHeadRef && ref.objectId == remoteHeadRef.objectId && refName.startsWith(Constants.R_HEADS)) {
        return refName.removePrefix(Constants.R_HEADS)
      }
    }
  }
  return null
}

private fun findBranchToCheckout(result: FetchResult): Ref? {
  val idHead = result.getAdvertisedRef(Constants.HEAD) ?: return null

  val master = result.getAdvertisedRef(Constants.R_HEADS + Constants.MASTER)
  if (master != null && master.objectId == idHead.objectId) {
    return master
  }

  return result.advertisedRefs.firstOrNull { it.name.startsWith(Constants.R_HEADS) && it.objectId == idHead.objectId }
}

fun Repository.processChildren(path: String,
                               filter: ((name: String) -> Boolean)? = null,
                               processor: (name: String, inputStream: InputStream) -> Boolean) {
  val lastCommitId = resolve(Constants.FETCH_HEAD) ?: return
  newObjectReader().use { reader ->
    val rootTreeWalk = TreeWalk.forPath(reader, path, RevWalk(reader).parseCommit(lastCommitId).tree)
    if (rootTreeWalk == null) {
      LOG.debug { "$path not found" }
      return
    }

    if (!rootTreeWalk.isSubtree) {
      // not a directory
      LOG.warn("File $path is not a directory")
      return
    }

    // https://github.com/centic9/jgit-cookbook/blob/master/src/main/java/org/dstadler/jgit/api/ListFilesOfCommitAndTag.java
    val treeWalk = TreeWalk(this)
    treeWalk.addTree(rootTreeWalk.getObjectId(0))
    treeWalk.isRecursive = false
    while (treeWalk.next()) {
      val fileMode = treeWalk.getFileMode(0)
      if (fileMode == FileMode.REGULAR_FILE || fileMode == FileMode.SYMLINK || fileMode == FileMode.EXECUTABLE_FILE) {
        val fileName = treeWalk.nameString
        if (filter != null && !filter(fileName)) {
          continue
        }

        val objectLoader = reader.open(treeWalk.getObjectId(0), Constants.OBJ_BLOB)
        // we ignore empty files
        if (objectLoader.size == 0L) {
          LOG.warn("File $path skipped because empty (length 0)")
          continue
        }

        if (!objectLoader.openStream().use { processor(fileName, it) }) {
          break
        }
      }
    }
  }
}

fun Repository.read(path: String): InputStream? {
  val lastCommitId = resolve(Constants.HEAD)
  if (lastCommitId == null) {
    LOG.warn("Repository ${directory.name} doesn't have HEAD")
    return null
  }

  val reader = newObjectReader()
  var releaseReader = true
  try {
    val treeWalk = TreeWalk.forPath(reader, path, RevWalk(reader).parseCommit(lastCommitId).tree) ?: return null
    val objectLoader = reader.open(treeWalk.getObjectId(0), Constants.OBJ_BLOB)
    val input = objectLoader.openStream()
    if (objectLoader.isLarge) {
      // we cannot release reader because input uses it internally (window cursor -> inflater)
      releaseReader = false
      return InputStreamWrapper(input, reader)
    }
    else {
      return input
    }
  }
  finally {
    if (releaseReader) {
      reader.close()
    }
  }
}

private class InputStreamWrapper(private val delegate: InputStream, private val reader: ObjectReader) : InputStream() {
  override fun read() = delegate.read()

  override fun read(b: ByteArray) = delegate.read(b)

  override fun read(b: ByteArray, off: Int, len: Int) = delegate.read(b, off, len)

  override fun hashCode() = delegate.hashCode()

  override fun toString() = delegate.toString()

  override fun reset() = delegate.reset()

  override fun mark(limit: Int) = delegate.mark(limit)

  override fun markSupported() = delegate.markSupported()

  override fun equals(other: Any?) = delegate == other

  override fun available() = delegate.available()

  override fun close() {
    @Suppress("ConvertTryFinallyToUseCall")
    try {
      delegate.close()
    }
    finally {
      reader.close()
    }
  }
}

internal fun Repository.getAheadCommitCount(): Int {
  try {
    // Always use local branch "master" - that's what we commit to
    val localBranchName = Constants.MASTER
    val trackingBranch = BranchConfig(config, localBranchName).trackingBranch
    LOG.warn("getAheadCommitCount: localBranch=$localBranchName, trackingBranch=$trackingBranch")

    val local = exactRef("${Constants.R_HEADS}$localBranchName")
    if (local == null) {
      LOG.warn("getAheadCommitCount: no local ref for $localBranchName")
      return -1
    }

    if (trackingBranch == null) {
      // No tracking branch configured - count all commits on local branch
      val walk = RevWalk(this)
      walk.markStart(walk.parseCommit(local.objectId))
      val count = walk.count()
      LOG.warn("getAheadCommitCount: no tracking branch, total local commits=$count")
      return count
    }

    val trackingRef = findRef(trackingBranch)
    if (trackingRef == null) {
      // Tracking branch configured but doesn't exist locally yet (never fetched)
      val walk = RevWalk(this)
      walk.markStart(walk.parseCommit(local.objectId))
      val count = walk.count()
      LOG.warn("getAheadCommitCount: tracking ref $trackingBranch not found, total local commits=$count")
      return count
    }

    val walk = RevWalk(this)
    val localCommit = walk.parseCommit(local.objectId)
    val trackingCommit = walk.parseCommit(trackingRef.objectId)

    // Find merge base
    walk.revFilter = RevFilter.MERGE_BASE
    walk.markStart(localCommit)
    walk.markStart(trackingCommit)
    val mergeBase = walk.next()
    walk.reset()

    // Count commits from local that are ahead of merge base
    walk.markStart(walk.parseCommit(local.objectId))
    if (mergeBase != null) {
      walk.markUninteresting(walk.parseCommit(mergeBase.id))
    }
    walk.revFilter = RevFilter.ALL

    val count = walk.count()
    LOG.warn("getAheadCommitCount: mergeBase=${mergeBase?.name}, ahead=$count")
    return count
  }
  catch (e: Exception) {
    LOG.warn("Failed to compute ahead commit count", e)
    return -1
  }
}

internal inline fun <T : AutoCloseable, R> T.use(block: (T) -> R): R {
  var closed = false
  try {
    return block(this)
  }
  catch (e: Exception) {
    closed = true
    try {
      close()
    }
    catch (closeException: Exception) {
      @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
      (e as java.lang.Throwable).addSuppressed(closeException)
    }
    throw e
  }
  finally {
    if (!closed) {
      close()
    }
  }
}

// FileRepositoryBuilder must be not used directly - using of system config must be disabled
// (no need, to avoid git exe discovering - it can cause https://youtrack.jetbrains.com/issue/IDEA-170795)
fun buildRepository(workTree: Path? = null, bare: Boolean = false, gitDir: Path? = null, mustExists: Boolean = false): Repository {
  val repositoryBuilder = FileRepositoryBuilder()
  if (bare) {
    repositoryBuilder.setBare()
  }
  else {
    workTree?.let {
      repositoryBuilder.setWorkTree(it.toFile())
    }
  }
  gitDir?.let {
    repositoryBuilder.setGitDir(gitDir.toFile())
  }
  repositoryBuilder.isMustExist = mustExists
  return repositoryBuilder.build()
}

fun buildBareRepository(gitDir: Path): Repository = buildRepository(bare = true, gitDir = gitDir)

internal fun createBareRepository(dir: Path): Repository {
  val repository = buildRepository(bare = true, gitDir = dir)
  repository.create(true)
  return repository
}