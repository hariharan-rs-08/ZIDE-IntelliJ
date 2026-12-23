package com.zoho.dzide.deploysync

import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.zoho.dzide.util.ConsoleUtil
import com.zoho.dzide.util.ProcessUtil
import com.zoho.dzide.util.ShellUtil
import com.zoho.dzide.util.ZeroProxyManager

/**
 * Runs one ZIDE ANT hook target the Eclipse `AntHookRunner` way:
 * `ant -f build.xml -Dbasedir=… clone -Dtarget=X -DREPOSITORY_PATH=… -DDEPLOYMENT_PATH=… -DZIDE.PARENT_SERVICE=…`.
 * Shared by Update Deployment, Run Hooks and the pre-launch hook.
 */
object AntHookExecutor {

    private val log = Logger.getInstance(AntHookExecutor::class.java)

    const val DEFAULT_TIMEOUT_MS = 300_000

    /** [console] may be null (tool window not created yet); output then goes to the IDE log only. */
    fun runAntHook(
        console: ConsoleView?,
        project: Project,
        antExec: String,
        buildXml: String,
        buildBaseDir: String,
        target: String,
        repositoryPath: String,
        deploymentPath: String,
        parentService: String,
        extraProps: Map<String, String>,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS
    ): Boolean {
        val extraArgs = extraProps.entries.joinToString(" ") {
            "-D${it.key}=${ShellUtil.shellEscapeSingleQuoted(it.value)}"
        }

        val command = ShellUtil.buildShellCommand(
            "\"$antExec\"",
            "-f", "\"$buildXml\"",
            "-Dbasedir=\"$buildBaseDir\"",
            "clone",
            "-Dtarget=$target",
            "-DREPOSITORY_PATH=$repositoryPath",
            "-DDEPLOYMENT_PATH=$deploymentPath",
            "-DZIDE.PARENT_SERVICE=$parentService",
            extraArgs
        )

        fun out(text: String, type: ConsoleViewContentType) {
            if (console != null) ConsoleUtil.print(console, project, text, type) else log.info(text.trimEnd())
        }

        out("$ ${command.last()}\n", ConsoleViewContentType.SYSTEM_OUTPUT)

        val result = ProcessUtil.executeCapturing(
            command = command,
            workingDir = repositoryPath,
            env = ZeroProxyManager.processEnv(),
            timeoutMs = timeoutMs
        )

        if (result.stdout.isNotBlank()) {
            out(result.stdout + "\n", ConsoleViewContentType.NORMAL_OUTPUT)
        }
        if (result.stderr.isNotBlank()) {
            out(result.stderr + "\n", ConsoleViewContentType.ERROR_OUTPUT)
        }

        return result.exitCode == 0
    }
}
