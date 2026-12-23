package com.zoho.dzide

import com.zoho.dzide.zide.ZideGitRepoSync
import com.zoho.dzide.zide.ZideGitRepoSync.Decision
import com.zoho.dzide.zide.ZideGitRepoSync.Outcome
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class ZideGitRepoSyncTest {

    // ---- pure decision / parsing ----

    @Test
    fun decideCoversAllCases() {
        assertEquals(Decision.UpToDate, ZideGitRepoSync.decide(0, 0, emptySet(), emptySet()))
        assertEquals(Decision.UpToDate, ZideGitRepoSync.decide(0, 2, setOf("a"), emptySet()))
        assertEquals(Decision.FastForward(3), ZideGitRepoSync.decide(3, 0, emptySet(), setOf("a")))
        assertEquals(Decision.FastForward(1), ZideGitRepoSync.decide(1, 0, setOf("local.txt"), setOf("other.txt")))
        assertEquals(Decision.Diverged(1, 2), ZideGitRepoSync.decide(2, 1, emptySet(), emptySet()))
        assertEquals(
            Decision.LocalEditsConflict(listOf("a.xml", "b.xml")),
            ZideGitRepoSync.decide(1, 0, setOf("b.xml", "a.xml", "c.xml"), setOf("a.xml", "b.xml", "d.xml"))
        )
    }

    @Test
    fun parsesPorcelainZIncludingRenames() {
        val out = " M deployment/x/install.xml\u0000?? new file.txt\u0000R  renamed.txt\u0000orig.txt\u0000A  added.txt\u0000"
        assertEquals(
            setOf("deployment/x/install.xml", "new file.txt", "renamed.txt", "orig.txt", "added.txt"),
            ZideGitRepoSync.parsePorcelainZ(out)
        )
        assertTrue(ZideGitRepoSync.parsePorcelainZ("").isEmpty())
    }

    @Test
    fun parsesLeftRightCountAndNameList() {
        assertEquals(0 to 3, ZideGitRepoSync.parseLeftRightCount("0\t3\n"))
        assertNull(ZideGitRepoSync.parseLeftRightCount("garbage"))
        assertEquals(setOf("a", "b c"), ZideGitRepoSync.parseNameListZ("a\u0000b c\u0000"))
    }

    // ---- real git, local bare remote (no network) ----

    private lateinit var root: File
    private lateinit var remote: File
    private lateinit var upstreamWork: File
    private lateinit var zide: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("zide-git-sync").toFile()
        remote = File(root, "remote.git")
        upstreamWork = File(root, "upstream")
        zide = File(root, "zide")
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun gitAvailable(): Boolean = try {
        ProcessBuilder("git", "--version").start().waitFor(10, TimeUnit.SECONDS)
    } catch (_: Exception) {
        false
    }

    private fun git(dir: File, vararg args: String): String {
        val p = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@example.com", *args))
            .directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue("git ${args.joinToString(" ")} timed out", p.waitFor(30, TimeUnit.SECONDS))
        assertEquals("git ${args.joinToString(" ")} failed: $out", 0, p.exitValue())
        return out
    }

    private fun commitUpstream(file: String, content: String) {
        File(upstreamWork, file).apply { parentFile.mkdirs(); writeText(content) }
        git(upstreamWork, "add", "-A")
        git(upstreamWork, "commit", "-q", "-m", "change $file")
        git(upstreamWork, "push", "-q", "origin", "HEAD:master")
    }

    /** remote.git with one commit, cloned as `upstream` (pusher) and `zide` (repo under test). */
    private fun initRepos() {
        git(root, "init", "-q", "--bare", "-b", "master", remote.path)
        git(root, "clone", "-q", remote.path, upstreamWork.path)
        git(upstreamWork, "checkout", "-q", "-b", "master")
        commitUpstream("deployment/svc/install.xml", "v1\n")
        commitUpstream("deployment/svc/Zide.properties", "a=1\n")
        git(root, "clone", "-q", "-b", "master", remote.path, zide.path)
    }

    private fun sync() = ZideGitRepoSync.sync(zide, ZideGitRepoSync.Timeouts.LAUNCH, gitExe = "git")

    @Test
    fun upToDate() {
        assumeTrue(gitAvailable())
        initRepos()
        assertEquals(Outcome.UP_TO_DATE, sync().outcome)
    }

    @Test
    fun fastForwardsAndKeepsUnrelatedLocalEdits() {
        assumeTrue(gitAvailable())
        initRepos()
        File(zide, "deployment/svc/install.xml").writeText("my local edit\n")
        commitUpstream("deployment/svc/Zide.properties", "a=2\n")
        commitUpstream("deployment/other/new.txt", "x\n")

        val result = sync()

        assertEquals(result.message, Outcome.UPDATED, result.outcome)
        assertEquals(2, result.commits)
        assertEquals("a=2\n", File(zide, "deployment/svc/Zide.properties").readText())
        assertTrue(File(zide, "deployment/other/new.txt").exists())
        assertEquals("my local edit\n", File(zide, "deployment/svc/install.xml").readText())
        assertEquals(Outcome.UP_TO_DATE, sync().outcome)
    }

    @Test
    fun skipsWhenIncomingTouchesLocallyEditedFile() {
        assumeTrue(gitAvailable())
        initRepos()
        File(zide, "deployment/svc/install.xml").writeText("my local edit\n")
        commitUpstream("deployment/svc/install.xml", "v2\n")
        val headBefore = git(zide, "rev-parse", "HEAD")

        val result = sync()

        assertEquals(result.message, Outcome.SKIPPED_LOCAL_EDITS, result.outcome)
        assertTrue(result.message.contains("deployment/svc/install.xml"))
        assertEquals("my local edit\n", File(zide, "deployment/svc/install.xml").readText())
        assertEquals(headBefore, git(zide, "rev-parse", "HEAD"))
    }

    @Test
    fun skipsWhenUntrackedFileWouldBeOverwritten() {
        assumeTrue(gitAvailable())
        initRepos()
        File(zide, "deployment/svc/extra.txt").writeText("mine\n")
        commitUpstream("deployment/svc/extra.txt", "theirs\n")

        val result = sync()

        assertEquals(result.message, Outcome.SKIPPED_LOCAL_EDITS, result.outcome)
        assertEquals("mine\n", File(zide, "deployment/svc/extra.txt").readText())
    }

    @Test
    fun skipsDivergedHistory() {
        assumeTrue(gitAvailable())
        initRepos()
        File(zide, "local.txt").writeText("l\n")
        git(zide, "add", "-A")
        git(zide, "commit", "-q", "-m", "local commit")
        commitUpstream("deployment/svc/Zide.properties", "a=3\n")
        val headBefore = git(zide, "rev-parse", "HEAD")

        val result = sync()

        assertEquals(result.message, Outcome.SKIPPED_DIVERGED, result.outcome)
        assertEquals(headBefore, git(zide, "rev-parse", "HEAD"))
    }

    @Test
    fun unreachableRemoteIsReportedAsOffline() {
        assumeTrue(gitAvailable())
        initRepos()
        git(zide, "remote", "set-url", "origin", File(root, "missing.git").path)

        val result = sync()

        assertEquals(result.message, Outcome.OFFLINE, result.outcome)
        assertTrue(result.message.contains("using local copy"))
    }

    @Test
    fun localOnlyBranchHasNoUpstream() {
        assumeTrue(gitAvailable())
        initRepos()
        git(zide, "checkout", "-q", "-b", "scratch")

        assertEquals(Outcome.NO_UPSTREAM, sync().outcome)
    }
}
