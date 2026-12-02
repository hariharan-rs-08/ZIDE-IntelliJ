package com.zoho.dzide.vcs

import com.intellij.openapi.diagnostic.Logger
import com.zoho.dzide.settings.CredentialResolver
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.LsRemoteCommand
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider

object GitService {

    private val log = Logger.getInstance(GitService::class.java)

    fun branchExists(
        repoUrl: String,
        branchName: String,
        credential: Pair<String, String>? = null
    ): Boolean {
        return try {
            val refs = lsRemote(repoUrl, credential)
            val fullRef = "refs/heads/$branchName"
            refs.any { it == fullRef }
        } catch (e: Exception) {
            log.warn("[GitService] Failed to check branch '$branchName' in $repoUrl: ${e.message}")
            throw e
        }
    }

    fun listRemoteBranches(
        repoUrl: String,
        credential: Pair<String, String>? = null
    ): List<String> {
        return try {
            lsRemote(repoUrl, credential)
                .filter { it.startsWith("refs/heads/") }
                .map { it.removePrefix("refs/heads/") }
                .sorted()
        } catch (e: Exception) {
            log.warn("[GitService] Failed to list branches from $repoUrl: ${e.message}")
            emptyList()
        }
    }

    private fun lsRemote(
        repoUrl: String,
        credential: Pair<String, String>? = null
    ): List<String> {
        val cmd: LsRemoteCommand = Git.lsRemoteRepository()
            .setRemote(repoUrl)
            .setHeads(true)

        when {
            credential != null -> {
                cmd.setCredentialsProvider(
                    UsernamePasswordCredentialsProvider(credential.first, credential.second)
                )
            }
            else -> {
                // System credential only (git's helper / ~/.netrc) when New Project fields are blank.
                CredentialResolver.resolveGitGlobal(repoUrl)?.let {
                    cmd.setCredentialsProvider(UsernamePasswordCredentialsProvider(it.username, it.secret))
                }
            }
        }

        return cmd.call().map { it.name }
    }
}
