package com.zoho.dzide.zide

import com.intellij.openapi.diagnostic.Logger
import com.zoho.dzide.settings.CredentialResolver
import com.zoho.dzide.settings.ZideSettingsState
import com.zoho.dzide.util.GitAskPass
import com.zoho.dzide.util.ProcessUtil
import com.zoho.dzide.util.ZeroProxyManager
import java.io.File
import java.nio.file.Path

/**
 * Updates a Git clone of the ZIDE config repo (`{workspace}/zide`) without ever touching local edits:
 * `git fetch`, then fast-forward only when no incoming file is locally modified and history has not diverged.
 * No stash, no reset, no rebase.
 */
object ZideGitRepoSync {

    private val log = Logger.getInstance(ZideGitRepoSync::class.java)

    enum class Outcome { UP_TO_DATE, UPDATED, SKIPPED_DIVERGED, SKIPPED_LOCAL_EDITS, NO_UPSTREAM, OFFLINE, AUTH_FAILED, FAILED }

    data class Result(val outcome: Outcome, val message: String, val commits: Int = 0) {
        val updated: Boolean get() = outcome == Outcome.UPDATED
    }

    sealed interface Decision {
        data object UpToDate : Decision
        data class FastForward(val behind: Int) : Decision
        data class Diverged(val ahead: Int, val behind: Int) : Decision
        data class LocalEditsConflict(val paths: List<String>) : Decision
    }

    data class Timeouts(val fetchMs: Long, val mergeMs: Long) {
        companion object {
            /** Project open / New Project: generous. */
            val BACKGROUND = Timeouts(fetchMs = 300_000, mergeMs = 120_000)
            /** Before Start/Debug: short, so a launch never hangs on the network. */
            val LAUNCH = Timeouts(fetchMs = 20_000, mergeMs = 30_000)
        }
    }

    private const val LOCAL_CMD_TIMEOUT_MS = 30_000

    /** Pure decision; [dirty] = locally modified/untracked paths, [incoming] = paths changed by upstream. */
    fun decide(behind: Int, ahead: Int, dirty: Set<String>, incoming: Set<String>): Decision {
        if (behind <= 0) return Decision.UpToDate
        if (ahead > 0) return Decision.Diverged(ahead, behind)
        val overlap = incoming.filter { it in dirty }.sorted()
        if (overlap.isNotEmpty()) return Decision.LocalEditsConflict(overlap)
        return Decision.FastForward(behind)
    }

    /** `git status --porcelain -z -uall` → paths (both sides of a rename/copy). */
    fun parsePorcelainZ(output: String): Set<String> {
        val result = linkedSetOf<String>()
        val entries = output.split('\u0000')
        var i = 0
        while (i < entries.size) {
            val entry = entries[i]
            i++
            if (entry.length < 4) continue
            val xy = entry.substring(0, 2)
            result.add(entry.substring(3))
            if (xy[0] == 'R' || xy[0] == 'C') {
                // -z: the original path follows as its own entry
                if (i < entries.size && entries[i].isNotEmpty()) result.add(entries[i])
                i++
            }
        }
        return result
    }

    /** NUL-separated path list (`git diff --name-only -z`). */
    fun parseNameListZ(output: String): Set<String> =
        output.split('\u0000').filter { it.isNotEmpty() }.toCollection(linkedSetOf())

    /** `git rev-list --left-right --count HEAD...@{u}` → (ahead, behind). */
    fun parseLeftRightCount(output: String): Pair<Int, Int>? {
        val parts = output.trim().split(Regex("""\s+"""))
        if (parts.size != 2) return null
        val ahead = parts[0].toIntOrNull() ?: return null
        val behind = parts[1].toIntOrNull() ?: return null
        return ahead to behind
    }

    fun sync(
        zideDir: File,
        timeouts: Timeouts,
        gitExe: String? = CredentialResolver.findGitExecutable() ?: "git",
        shouldCancel: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ): Result {
        val git = gitExe ?: "git"
        val dir = zideDir.absolutePath

        fun local(vararg args: String) =
            ProcessUtil.executeCapturing(listOf(git, *args), dir, baseEnv(), LOCAL_CMD_TIMEOUT_MS)

        val upstream = local("rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}")
        if (upstream.exitCode != 0) {
            return Result(Outcome.NO_UPSTREAM, "no upstream branch configured (detached HEAD or local-only branch); using local copy")
        }

        val fetch = runRemote(git, dir, listOf("fetch", "--quiet"), timeouts.fetchMs, shouldCancel, onProgress)
        if (fetch != null) return fetch

        val counts = parseLeftRightCount(local("rev-list", "--left-right", "--count", "HEAD...@{u}").stdout)
            ?: return Result(Outcome.FAILED, "could not compare with ${upstream.stdout.trim()}; using local copy")
        val (ahead, behind) = counts

        val decision = if (behind > 0 && ahead == 0) {
            val dirty = parsePorcelainZ(local("status", "--porcelain", "-z", "--untracked-files=all").stdout)
            val incoming = if (dirty.isEmpty()) emptySet()
            else parseNameListZ(local("diff", "--name-only", "--no-renames", "-z", "HEAD", "@{u}").stdout)
            decide(behind, ahead, dirty, incoming)
        } else {
            decide(behind, ahead, emptySet(), emptySet())
        }

        return when (decision) {
            Decision.UpToDate -> Result(Outcome.UP_TO_DATE, "up to date")
            is Decision.Diverged -> Result(
                Outcome.SKIPPED_DIVERGED,
                "skipped — ${decision.ahead} local commit(s) and ${decision.behind} incoming; pull manually in $dir"
            )
            is Decision.LocalEditsConflict -> Result(
                Outcome.SKIPPED_LOCAL_EDITS,
                "skipped — incoming changes touch ${decision.paths.size} locally edited file(s): " +
                    decision.paths.take(5).joinToString(", ") + if (decision.paths.size > 5) ", …" else ""
            )
            is Decision.FastForward -> {
                onProgress("git merge --ff-only")
                val merge = try {
                    ProcessUtil.executeStreamingAndWait(
                        command = listOf(git, "merge", "--ff-only", "--quiet", "@{u}"),
                        workingDir = dir,
                        env = baseEnv(),
                        timeoutMs = timeouts.mergeMs,
                        shouldCancel = shouldCancel
                    )
                } catch (e: IllegalStateException) {
                    return Result(Outcome.FAILED, "fast-forward timed out; using local copy")
                }
                if (merge.exitCode != 0) {
                    val detail = lastLine(merge.stderr + merge.stdout)
                    Result(Outcome.FAILED, "fast-forward failed ($detail); using local copy")
                } else {
                    log.info("ZIDE config repo fast-forwarded ${decision.behind} commit(s) at $dir")
                    Result(Outcome.UPDATED, "updated ${decision.behind} commit(s)", decision.behind)
                }
            }
        }
    }

    /**
     * Network command with Settings Git credentials (askpass, nothing stored) or the system credential helper.
     * Returns null on success, or the failure [Result].
     */
    private fun runRemote(
        git: String,
        dir: String,
        args: List<String>,
        timeoutMs: Long,
        shouldCancel: () -> Boolean,
        onProgress: (String) -> Unit
    ): Result? {
        val env = baseEnv().toMutableMap()
        val creds = settingsGitCredential()
        var askPass: Path? = null
        val command = mutableListOf(git)
        try {
            if (creds != null) {
                askPass = GitAskPass.createScript()
                GitAskPass.applyTo(env, askPass, creds.first, creds.second)
                command += listOf("-c", "credential.helper=")
            }
            command += args
            onProgress("git ${args.first()}")
            val out = try {
                ProcessUtil.executeStreamingAndWait(
                    command = command,
                    workingDir = dir,
                    env = env,
                    timeoutMs = timeoutMs,
                    shouldCancel = shouldCancel
                )
            } catch (e: IllegalStateException) {
                return Result(Outcome.OFFLINE, "git ${args.first()} timed out after ${timeoutMs / 1000}s; using local copy")
            }
            if (out.exitCode == 0) return null
            val text = out.stderr + out.stdout
            val detail = ZideConfigRepoService.redactUrlUserInfo(lastLine(text))
            return if (CredentialResolver.looksLikeAuthFailure(text)) {
                Result(Outcome.AUTH_FAILED, "git authentication failed ($detail); using local copy. Check Settings > Tools > Zide > Git")
            } else {
                Result(Outcome.OFFLINE, "git ${args.first()} failed ($detail); using local copy")
            }
        } finally {
            GitAskPass.deleteQuietly(askPass)
        }
    }

    private fun settingsGitCredential(): Pair<String, String>? = try {
        val settings = ZideSettingsState.getInstance()
        val user = settings.gitUsername.trim()
        val pass = settings.getPassword(ZideSettingsState.KEY_GIT_PASSWORD)
        if (user.isNotEmpty() && pass.isNotEmpty()) user to pass else null
    } catch (_: Exception) {
        null // no Application in unit tests
    }

    private fun baseEnv(): Map<String, String> {
        val env = try {
            ZeroProxyManager.processEnv().toMutableMap()
        } catch (_: Exception) {
            mutableMapOf()
        }
        env["GIT_TERMINAL_PROMPT"] = "0"
        env["LC_ALL"] = "C"
        return env
    }

    private fun lastLine(text: String): String =
        text.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }?.take(200) ?: "no output"
}
