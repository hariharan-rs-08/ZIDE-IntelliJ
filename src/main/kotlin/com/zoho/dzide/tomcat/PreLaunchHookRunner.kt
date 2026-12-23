package com.zoho.dzide.tomcat

import com.intellij.execution.ui.ConsoleView
import com.intellij.openapi.project.Project
import com.zoho.dzide.actions.UpdateDeploymentAction
import com.zoho.dzide.deploysync.AntHookExecutor
import com.zoho.dzide.deploysync.AntResolver
import com.zoho.dzide.model.TomcatServer
import com.zoho.dzide.parser.ModuleZidePropsParser
import com.zoho.dzide.zide.ZideConfigParser
import java.io.File
import java.nio.file.Path

/**
 * Eclipse `ZideServiceMenuListener.preLaunchHook` parity: before Start/Debug, run the ANT targets listed in
 * the service's `Zide.properties` key `hooks.preservicelaunch.all.calltasks` (via `zide_build/build.xml`,
 * `clone -Dtarget=X`). A configured hook that fails, or cannot run, aborts the launch.
 */
object PreLaunchHookRunner {

    sealed interface Plan {
        /** No pre-launch targets configured: nothing to do. */
        data object None : Plan
        data class Blocked(val targets: List<String>, val reason: String) : Plan
        data class Ready(
            val targets: List<String>,
            val antExec: String,
            val buildXml: String,
            val buildBaseDir: String,
            val repositoryPath: String,
            val deploymentPath: String,
            val parentService: String,
            val extraProps: Map<String, String>
        ) : Plan
    }

    data class Result(val ok: Boolean, val message: String?)

    private val PASSED_EXPLICITLY = setOf("REPOSITORY_PATH", "DEPLOYMENT_PATH", "ZIDE.PARENT_SERVICE")

    /** `Zide.properties` for [server]: stored path (with `$PROJECT_DIR$` expanded), else zide folder + module dir. */
    fun resolveZidePropertiesPath(server: TomcatServer, projectPath: String): String? {
        server.zidePropertiesPath?.takeIf { it.isNotBlank() }?.let { return expandProjectDir(it, projectPath) }
        val zideFolder = server.zideFolderPath?.takeIf { it.isNotBlank() } ?: return null
        val moduleDir = server.repositoryModuleDir?.takeIf { it.isNotBlank() } ?: return null
        return ModuleZidePropsParser.resolveModuleZidePropsPath(
            expandProjectDir(zideFolder, projectPath),
            moduleDir,
            server.deployType?.takeIf { it.isNotBlank() } ?: "M19"
        )
    }

    /** Pure: decides what would run. [antHome] null = ANT not resolved. */
    fun plan(
        server: TomcatServer,
        projectPath: String,
        repositoryPath: String,
        serviceProps: Map<String, String>,
        antHome: String?
    ): Plan {
        val propsPath = resolveZidePropertiesPath(server, projectPath)
        val targets = ModuleZidePropsParser.parseTargetList(
            ModuleZidePropsParser.readModuleZidePropsDataFromFile(propsPath).preLaunchTasksRaw
        )
        if (targets.isEmpty()) return Plan.None

        val buildXml = server.zideBuildXmlPath?.takeIf { it.isNotBlank() }?.let { expandProjectDir(it, projectPath) }
            ?: Path.of(repositoryPath, ".zide_resources", "zide_build", "build.xml").toString()
        val buildBaseDir = server.zideBuildBaseDir?.takeIf { it.isNotBlank() }?.let { expandProjectDir(it, projectPath) }
            ?: File(buildXml).parent

        if (antHome == null) {
            return Plan.Blocked(targets, "ANT not found (set ANT_HOME); pre-launch hook ${targets.joinToString(", ")} cannot run")
        }
        if (!File(buildXml).isFile) {
            return Plan.Blocked(targets, "build.xml not found at $buildXml; pre-launch hook ${targets.joinToString(", ")} cannot run")
        }
        return Plan.Ready(
            targets = targets,
            antExec = AntResolver.resolveAntExecutable(antHome),
            buildXml = buildXml,
            buildBaseDir = buildBaseDir,
            repositoryPath = repositoryPath,
            deploymentPath = expandProjectDir(server.path, projectPath),
            parentService = serviceProps["ZIDE.PARENT_SERVICE"].orEmpty(),
            extraProps = serviceProps.filterKeys { it !in PASSED_EXPLICITLY }
        )
    }

    /** Runs the configured targets in order; stops at the first failure. */
    fun run(project: Project, server: TomcatServer, console: ConsoleView?, log: (String) -> Unit): Result {
        val projectPath = project.basePath ?: return Result(true, null)
        val repositoryPath = UpdateDeploymentAction.readRepositoryPath(projectPath) ?: projectPath
        val serviceProps = ZideConfigParser.readZideConfig(projectPath)?.service?.properties
            ?: server.zideRuntimeProperties
            ?: emptyMap()
        val antHome = AntResolver.resolveAntHome(projectPath, server.antHomeResolvedPath)

        return when (val plan = plan(server, projectPath, repositoryPath, serviceProps, antHome)) {
            Plan.None -> Result(true, null)
            is Plan.Blocked -> Result(false, plan.reason)
            is Plan.Ready -> {
                log("Running pre-launch hook: ${plan.targets.joinToString(", ")}")
                for (target in plan.targets) {
                    val ok = AntHookExecutor.runAntHook(
                        console = console,
                        project = project,
                        antExec = plan.antExec,
                        buildXml = plan.buildXml,
                        buildBaseDir = plan.buildBaseDir,
                        target = target,
                        repositoryPath = plan.repositoryPath,
                        deploymentPath = plan.deploymentPath,
                        parentService = plan.parentService,
                        extraProps = plan.extraProps
                    )
                    if (!ok) return Result(false, "Pre-launch hook '$target' failed — server not started")
                }
                log("Pre-launch hook completed.")
                Result(true, null)
            }
        }
    }

    private fun expandProjectDir(path: String, projectPath: String): String =
        path.replace("\$PROJECT_DIR\$", projectPath)
}
