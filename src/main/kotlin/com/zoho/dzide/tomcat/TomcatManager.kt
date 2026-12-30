package com.zoho.dzide.tomcat

import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.ConsoleViewContentType
import com.intellij.execution.RunManager
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.compiler.CompilerManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.roots.CompilerModuleExtension
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.OrderRootType
import com.intellij.openapi.roots.libraries.LibraryTablesRegistrar
import com.zoho.dzide.config.replacer.ConfigReplacerRunner
import com.zoho.dzide.model.TomcatServer
import com.zoho.dzide.parser.ModuleZidePropsParser
import com.zoho.dzide.parser.PathResolver
import com.zoho.dzide.settings.ZideSettingsState
import com.zoho.dzide.util.NotificationUtil
import com.zoho.dzide.util.PortOwnership
import com.zoho.dzide.util.PortUtil
import com.zoho.dzide.util.ShellUtil
import com.zoho.dzide.util.ZeroProxy
import com.zoho.dzide.util.ZeroProxyManager
import com.zoho.dzide.zide.DeploymentConfigPatcher
import com.zoho.dzide.zide.ZideConfigParser
import com.zoho.dzide.zide.ZideConfigRepoService
import com.intellij.openapi.diagnostic.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists

@Service(Service.Level.PROJECT)
class TomcatManager(private val project: Project) : Disposable {

    private val log = Logger.getInstance(TomcatManager::class.java)

    var consoleView: ConsoleView? = null
    var appLogsConsoleView: ConsoleView? = null
    private val serverProcesses = ConcurrentHashMap<String, OSProcessHandler>()
    private val serverProvider: TomcatServerProvider
        get() = TomcatServerProvider.getInstance(project)

    fun ensureToolWindow(callback: () -> Unit) {
        val toolWindow = com.intellij.openapi.wm.ToolWindowManager.getInstance(project).getToolWindow("SAS-ZIDE")
        if (toolWindow == null) {
            com.zoho.dzide.util.NotificationUtil.error(project, "SAS-ZIDE tool window not found.")
            return
        }
        toolWindow.activate {
            callback()
        }
    }

    private fun log(message: String) {
        val timestamped = "[${java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))}] $message\n"
        consoleView?.print(timestamped, ConsoleViewContentType.NORMAL_OUTPUT)
    }

    private fun logError(message: String) {
        val timestamped = "[${java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))}] $message\n"
        consoleView?.print(timestamped, ConsoleViewContentType.ERROR_OUTPUT)
    }

    private val suppressedStderrPatterns = listOf(
        "too many arguments",
        "Picked up JDK_JAVA_OPTIONS",
        "validation was turned on but",
        "Document root element",
        "Document is invalid: no grammar found"
    )

    private fun shouldSuppressStderr(line: String): Boolean {
        return suppressedStderrPatterns.any { line.contains(it, ignoreCase = true) }
    }

    fun normalizeContextPath(contextPath: String?): String {
        val raw = (contextPath ?: "ROOT").trim()
        if (raw.isEmpty() || raw == "/") return "ROOT"
        val cleaned = raw.trimStart('/')
        return cleaned.ifEmpty { "ROOT" }
    }

    fun getApplicationUrl(server: TomcatServer, contextPath: String): String {
        val normalized = normalizeContextPath(contextPath)
        return if (normalized == "ROOT") {
            "http://localhost:${server.port}"
        } else {
            "http://localhost:${server.port}/$normalized"
        }
    }

    private fun resolveEffectiveLaunchArgs(server: TomcatServer): String? {
        val latestFromProperties = server.zidePropertiesPath?.let {
            ModuleZidePropsParser.readLaunchVmArgumentsFromProperties(it)
        }
        if (latestFromProperties != null && latestFromProperties != server.zideLaunchVmArguments) {
            serverProvider.updateServer(server.id, mapOf("zideLaunchVmArguments" to latestFromProperties))
        }
        val zideArgs = (latestFromProperties ?: server.zideLaunchVmArguments ?: "").trim()
        val manualArgs = (server.manualLaunchArgs ?: "").trim()
        val merged = listOf(zideArgs, manualArgs).filter { it.isNotEmpty() }.joinToString(" ").trim()
        val proxyArgs = ZeroProxyManager.launchProxyArgs(server)
        val withProxy = ZeroProxy.mergeLaunchArgs(merged, proxyArgs)
        if (proxyArgs != null && withProxy != merged.ifEmpty { null }) {
            log("Zero Agent is on. Adding ZeroTrust proxy VM arguments: $proxyArgs")
        }
        return withProxy
    }

    /**
     * Java runtime for Tomcat: Project SDK → service.xml ZIDE.PROJECT_JRE_HOME → JRE_HOME/JAVA_HOME.
     * Returns false (start must abort) when the stored path is not a valid Java home.
     */
    private fun applyJavaRuntime(server: TomcatServer, env: MutableMap<String, String>): Boolean {
        val projectPath = project.basePath
        if (projectPath == null) {
            log("Java runtime: inherited from environment")
            return true
        }
        ProjectJreResolver.syncToServiceXml(project)?.let {
            log("Updated ${ProjectJreResolver.PROPERTY} in service.xml from Project SDK: $it")
        }
        val jreHome = ProjectJreResolver.storedJreHome(projectPath)
        if (jreHome == null) {
            log("Java runtime: inherited from environment (no Project SDK / ${ProjectJreResolver.PROPERTY})")
            return true
        }
        if (!ProjectJreResolver.isValidJavaHome(jreHome)) {
            val message = "Java runtime not found at $jreHome (${ProjectJreResolver.PROPERTY}). " +
                "Pick an installed JDK in File > Project Structure > Project > SDK. Server will not start."
            logError(message)
            NotificationUtil.error(project, message)
            return false
        }
        env["JRE_HOME"] = jreHome
        env["JAVA_HOME"] = jreHome
        log("Java runtime: $jreHome")
        if (ProjectJreResolver.setenvOverridesJava(server.path)) {
            logError(
                "Warning: ${Path.of(server.path, "bin", "setenv.sh")} sets JRE_HOME/JAVA_HOME and overrides the Project SDK. " +
                    "Remove it from setenv.sh to use $jreHome."
            )
        }
        return true
    }

    /** Null when the start must be aborted (invalid Java runtime). */
    private fun buildCatalinaEnvVars(server: TomcatServer, debugPort: Int? = null): Map<String, String>? {
        val env = mutableMapOf("CATALINA_PID" to "pid.file")
        if (!applyJavaRuntime(server, env)) return null
        if (debugPort != null) {
            env["JPDA_ADDRESS"] = "*:$debugPort"
            env["JPDA_TRANSPORT"] = "dt_socket"
            env["JPDA_SUSPEND"] = "y"
        }
        val launchArgs = resolveEffectiveLaunchArgs(server)
        if (launchArgs != null) {
            env["CATALINA_OPTS"] = launchArgs
            log("Applying launch VM arguments for ${server.name}.")
        }
        return env
    }

    fun patchDeploymentConfigs(server: TomcatServer, force: Boolean = false): Boolean {
        val projectPath = project.basePath ?: return false
        ZideConfigParser.clearCache(projectPath)
        val zideConfig = ZideConfigParser.readZideConfig(projectPath) ?: return false
        val serviceProps = zideConfig.service?.properties ?: return false
        val zideProps = zideConfig.properties?.properties ?: emptyMap()

        val dbName = zideProps["ZIDE_DB_NAME"]?.trim()?.ifEmpty { null }
            ?: zideProps["ZIDE.DB_NAME"]?.trim()?.ifEmpty { null }
        if (dbName == null) {
            val message = "Database name is missing in .zide_resources/zide_properties.xml (ZIDE_DB_NAME). Server will not start."
            logError(message)
            NotificationUtil.error(project, message)
            return false
        }

        val deploymentFolder = serviceProps["ZIDE.DEPLOYMENT_FOLDER"]
        if (deploymentFolder == null || serviceProps["ZIDE.PARENT_SERVICE"] == null) {
            log("Skipping config patching: missing DEPLOYMENT_FOLDER or PARENT_SERVICE.")
            return true
        }
        val tomcatHome = ConfigReplacerRunner.resolveReplaceRoot(projectPath, serviceProps, deploymentFolder)
        if (Path.of(tomcatHome).normalize() != Path.of(server.path).normalize()) {
            logError("Tomcat home from ZIDE config ($tomcatHome) differs from server path (${server.path}); configs are applied to $tomcatHome.")
        }
        val patchCtx = DeploymentConfigPatcher.buildPatchContext(serviceProps, zideProps, tomcatHome)
            ?: return true
        val hasInstallXml = ConfigReplacerRunner.resolveInstallXml(projectPath, serviceProps) != null

        copyEclipseServersServerXml(server, patchCtx)

        val forceEveryStart = force || com.zoho.dzide.settings.ZideSettingsState.getInstance().replacerEveryStart
        if (DeploymentConfigPatcher.shouldReplace(serviceProps, forceEveryStart)) {
            applyConfigReplacements(projectPath, serviceProps, zideProps, patchCtx, hasInstallXml)
            ZideConfigParser.setServiceProperty(projectPath, "ZIDE.DO_REPLACE", "true")
        } else {
            log("Skipping config replacement: ZIDE.DO_REPLACE=true (already applied).")
        }

        // Eclipse createTomcatSetup runs on every launch, independent of DO_REPLACE.
        if (hasInstallXml) buildServerXml(patchCtx)
        fixHttpsConnectors(patchCtx)
        copyServerXmlToWebapp(server, patchCtx)
        return true
    }

    /**
     * Eclipse createTomcatSetup parity: server.xml.orig (processed by install.xml) → server.xml,
     * then Context / shutdown port / deployOnStartup / HTTP port.
     */
    private fun buildServerXml(patchCtx: DeploymentConfigPatcher.PatchContext) {
        try {
            if (!DeploymentConfigPatcher.rebuildServerXmlFromOrig(patchCtx)) {
                log("conf/server.xml.orig not found; keeping existing conf/server.xml.")
                return
            }
            log("Rebuilt conf/server.xml from conf/server.xml.orig.")
            if (DeploymentConfigPatcher.patchServerXml(patchCtx)) {
                log("  Patched server.xml (Context, shutdown port, deployOnStartup, HTTP port)")
            }
        } catch (e: Exception) {
            logError("Failed to build server.xml: ${e.message}")
        }
    }

    /**
     * Tomcat 8.5+ HTTPS connector form for whatever install.xml / server.xml.orig produced
     * (legacy keystoreFile attributes → SSLHostConfig, duplicates removed). Never adds a connector.
     */
    private fun fixHttpsConnectors(patchCtx: DeploymentConfigPatcher.PatchContext) {
        try {
            val fix = DeploymentConfigPatcher.fixHttpsConnectors(patchCtx, project)
            logHttpsActions(fix.actions)
            if (fix.keystoreMissing) logError("  Keystore missing in tomcat/conf/ — HTTPS will not work (App. Server must ship it)")
        } catch (e: Exception) {
            logError("HTTPS connector check failed: ${e.message}")
        }
    }

    private fun logHttpsActions(actions: List<String>) {
        for (action in actions) {
            if (action.startsWith("WARNING:")) logError("  ${action.removePrefix("WARNING:").trim()}") else log("  $action")
        }
    }

    private fun applyConfigReplacements(
        projectPath: String,
        serviceProps: Map<String, String>,
        zideProps: Map<String, String>,
        patchCtx: DeploymentConfigPatcher.PatchContext,
        hasInstallXml: Boolean
    ) {
        // Prefer product install.xml / install.properties; fall back to hardcoded patcher.
        val replacerResult = ConfigReplacerRunner.run(
            projectPath = projectPath,
            deploymentFolder = patchCtx.deploymentFolder,
            serviceProps = serviceProps,
            zideProps = zideProps,
            branch = serviceProps["ZIDE.REPOSITORY_TRUNK"] ?: "default"
        )

        if (replacerResult.applied || hasInstallXml) {
            log("Applied data-driven config replacements (${replacerResult.filesTouched} file(s)).")
            for (msg in replacerResult.messages) log("  $msg")
        } else {
            log("Patching deployment configs for ${patchCtx.parentService}...")
            val result = DeploymentConfigPatcher.patchAll(patchCtx, project)
            logHttpsActions(result.httpsActions)
            if (result.serverXmlPatched) log("  Patched server.xml (Context, shutdown port, HTTP port)")
            if (result.webXmlPatched) log("  Patched web.xml (JSP servlet for dynamic compilation)")
            if (result.persistencePatched) log("  Patched persistence-configurations.xml (DBName, DSAdapter, StartDBServer)")
            if (result.securityPatched) log("  Patched security-properties.xml (IAM server, service name, logout URL)")
            if (result.configPropertiesPatched) log("  Patched configuration.properties (DB driver, URL, port, vendor, credentials)")
            if (result.keystoreMissing) logError("  Keystore missing in tomcat/conf/ — HTTPS will not work (App. Server must ship it)")
            for (err in result.errors) {
                logError("  Patch error: $err")
            }
            if (result.httpsActions.isEmpty() && !result.serverXmlPatched && !result.webXmlPatched &&
                !result.persistencePatched && !result.securityPatched && !result.configPropertiesPatched &&
                result.errors.isEmpty()
            ) {
                log("  Config files already up to date.")
            }
        }
    }

    /**
     * Runs postzidedeploy.sh from the project's resources/zide-scripts/ directory.
     * This script copies app.properties into the deployment's WEB-INF/conf/ folder.
     */
    private fun runPostZideDeployScript(server: TomcatServer) {
        val projectPath = project.basePath ?: return
        val scriptPath = Path.of(projectPath, "resources", "zide-scripts", "postzidedeploy.sh")
        if (!scriptPath.exists()) {
            log("postzidedeploy.sh not found at $scriptPath, skipping.")
            return
        }

        val deploymentFolder = server.zideRuntimeProperties?.get("ZIDE.DEPLOYMENT_FOLDER") ?: return
        val deploymentBase = Path.of(deploymentFolder, "AdventNet", "Sas").toString()

        log("Running postzidedeploy.sh...")
        val command = ShellUtil.buildShellCommand(
            "chmod", "+x", "\"$scriptPath\"",
            "&&", "sh", "\"$scriptPath\"", "\"$deploymentBase\""
        )
        val result = com.zoho.dzide.util.ProcessUtil.executeCapturing(
            command = command,
            workingDir = deploymentFolder,
            timeoutMs = 30_000
        )
        if (result.stdout.isNotBlank()) log(result.stdout.trim())
        if (result.stderr.isNotBlank()) logError(result.stderr.trim())
        if (result.exitCode == 0) {
            log("postzidedeploy.sh completed successfully.")
        } else {
            logError("postzidedeploy.sh failed with exit code ${result.exitCode}")
        }
    }

    /**
     * Legacy fallback for deployments without tomcat/conf/server.xml.orig:
     * copy Eclipse WTP's Servers/{parentService}-config/server.xml → tomcat/conf/server.xml.
     * When server.xml.orig exists, server.xml is built from it instead (see [buildServerXml]).
     */
    private fun copyEclipseServersServerXml(server: TomcatServer, patchCtx: DeploymentConfigPatcher.PatchContext) {
        val tomcatConfDir = Path.of(patchCtx.tomcatHome, "conf")
        if (tomcatConfDir.resolve("server.xml.orig").exists()) return
        val parentService = server.zideRuntimeProperties?.get("ZIDE.PARENT_SERVICE") ?: patchCtx.parentService

        // Resolve Servers/{parentService}-config/ relative to workspace root
        // Deployment folder is {workspace}/deployment/{service}, so workspace = deployment/../..
        val workspaceRoot = Path.of(patchCtx.deploymentFolder).parent?.parent
        val serversServerXml = workspaceRoot?.resolve("Servers")?.resolve("$parentService-config")?.resolve("server.xml")
        if (serversServerXml != null && serversServerXml.exists()) {
            Files.copy(serversServerXml, tomcatConfDir.resolve("server.xml"), StandardCopyOption.REPLACE_EXISTING)
            log("Copied Servers/$parentService-config/server.xml → tomcat/conf/server.xml")
        } else {
            log("Servers/$parentService-config/server.xml not found, skipping. Tomcat conf server.xml unchanged.")
        }
    }

    /**
     * Copies the final tomcat/conf/server.xml → webapps/{parentService}/WEB-INF/conf/server.xml
     * (the app needs a copy of the current tomcat conf server.xml).
     */
    private fun copyServerXmlToWebapp(server: TomcatServer, patchCtx: DeploymentConfigPatcher.PatchContext) {
        val parentService = server.zideRuntimeProperties?.get("ZIDE.PARENT_SERVICE") ?: patchCtx.parentService
        val tomcatConfServerXml = Path.of(patchCtx.tomcatHome, "conf", "server.xml")
        val webappConfDir = Path.of(patchCtx.tomcatHome, "webapps", parentService, "WEB-INF", "conf")

        if (tomcatConfServerXml.exists() && webappConfDir.exists()) {
            Files.copy(tomcatConfServerXml, webappConfDir.resolve("server.xml"), StandardCopyOption.REPLACE_EXISTING)
            log("Copied tomcat/conf/server.xml → webapps/$parentService/WEB-INF/conf/server.xml")
        } else {
            if (!tomcatConfServerXml.exists()) logError("tomcat/conf/server.xml not found, skipping copy to webapp.")
            if (!webappConfDir.exists()) logError("webapps/$parentService/WEB-INF/conf/ not found, skipping copy.")
        }
    }

    private fun cleanTomcatWorkDirectory(server: TomcatServer) {
        val workDir = Path.of(server.path, "work")
        if (workDir.exists()) {
            workDir.toFile().deleteRecursively()
            Files.createDirectories(workDir)
            log("Cleaned Tomcat work directory.")
        }
    }

    fun configureProjectLibraries(server: TomcatServer) {
        val projectPath = project.basePath ?: return
        val parentService = server.zideRuntimeProperties?.get("ZIDE.PARENT_SERVICE")
            ?: ZideConfigParser.readZideConfig(projectPath)?.service?.properties?.get("ZIDE.PARENT_SERVICE")
        val webappName = PathResolver.resolveWebappDirectory(server.path, parentService) ?: return
        val libDir = Path.of(server.path, "webapps", webappName, "WEB-INF", "lib")
        if (!libDir.toFile().exists()) return

        val jars = libDir.toFile().listFiles()?.filter { it.extension == "jar" }?.sortedBy { it.name } ?: return
        if (jars.isEmpty()) return

        val desiredUrls = jars.map { "jar://${it.absolutePath}!/" }.toSet()
        val libraryName = "ZIDE-WEB-INF-lib"

        ApplicationManager.getApplication().invokeAndWait {
            ApplicationManager.getApplication().runWriteAction {
                try {
                    val libraryTable = LibraryTablesRegistrar.getInstance().getLibraryTable(project)
                    var library = libraryTable.getLibraryByName(libraryName)

                    if (library != null) {
                        val currentUrls = library.getUrls(OrderRootType.CLASSES).toSet()
                        if (currentUrls == desiredUrls) {
                            log("Project library $libraryName already up to date (${jars.size} JAR(s)).")
                        } else {
                            val libModel = library.modifiableModel
                            for (url in libModel.getUrls(OrderRootType.CLASSES)) {
                                libModel.removeRoot(url, OrderRootType.CLASSES)
                            }
                            for (url in desiredUrls.sorted()) {
                                libModel.addRoot(url, OrderRootType.CLASSES)
                            }
                            libModel.commit()
                            log("Updated $libraryName in place (${jars.size} JAR(s) from WEB-INF/lib/).")
                        }
                    } else {
                        val tableModel = libraryTable.modifiableModel
                        library = tableModel.createLibrary(libraryName)
                        val libModel = library!!.modifiableModel
                        for (url in desiredUrls.sorted()) {
                            libModel.addRoot(url, OrderRootType.CLASSES)
                        }
                        libModel.commit()
                        tableModel.commit()
                        log("Created $libraryName with ${jars.size} JAR(s) from WEB-INF/lib/.")
                    }

                    val resolvedLibrary = libraryTable.getLibraryByName(libraryName) ?: library ?: return@runWriteAction
                    for (module in ModuleManager.getInstance(project).modules) {
                        val rootModel = ModuleRootManager.getInstance(module).modifiableModel
                        val alreadyHas = rootModel.orderEntries.any {
                            it is com.intellij.openapi.roots.LibraryOrderEntry && it.libraryName == libraryName
                        }
                        if (!alreadyHas) {
                            rootModel.addLibraryEntry(resolvedLibrary)
                            rootModel.commit()
                        } else {
                            rootModel.dispose()
                        }
                    }
                } catch (e: Exception) {
                    log("Failed to configure project libraries: ${e.message}")
                }
            }
        }
    }

    fun configureCompilerOutputForDeployment(server: TomcatServer) {
        val projectPath = project.basePath ?: return
        val parentService = server.zideRuntimeProperties?.get("ZIDE.PARENT_SERVICE")
            ?: ZideConfigParser.readZideConfig(projectPath)?.service?.properties?.get("ZIDE.PARENT_SERVICE")
        val webappName = PathResolver.resolveWebappDirectory(server.path, parentService) ?: run {
            log("configureCompilerOutput: cannot resolve webapp directory for ${server.name}")
            return
        }
        val modules = ModuleManager.getInstance(project).modules
        if (modules.isEmpty()) {
            log("configureCompilerOutput: no modules found in project, skipping")
            return
        }
        // Only redirect into a real deployed webapp — never invent webapps/{name}/WEB-INF.
        val webinfDir = Path.of(server.path, "webapps", webappName, "WEB-INF")
        if (!webinfDir.exists()) {
            log(
                "configureCompilerOutput: WEB-INF missing at $webinfDir — " +
                    "skipping redirect (avoid phantom empty webapp)"
            )
            return
        }
        val outputPath = webinfDir.resolve("classes")
        if (!outputPath.exists()) {
            try {
                Files.createDirectories(outputPath)
                log("Created WEB-INF/classes: $outputPath")
            } catch (e: Exception) {
                log("Failed to create WEB-INF/classes: ${e.message}")
                return
            }
        }

        // WAR-deployed classes live here; clearing on rebuild would wipe them → 404.
        val compilerConfig = com.intellij.compiler.CompilerWorkspaceConfiguration.getInstance(project)
        if (compilerConfig.CLEAR_OUTPUT_DIRECTORY) {
            compilerConfig.CLEAR_OUTPUT_DIRECTORY = false
            log("Disabled Clear output directory on rebuild (protects deployment WEB-INF/classes)")
        }

        com.intellij.debugger.settings.DebuggerSettings.getInstance().RUN_HOTSWAP_AFTER_COMPILE =
            com.intellij.debugger.settings.DebuggerSettings.RUN_HOTSWAP_ALWAYS

        val outputUrl = "file://${outputPath.toAbsolutePath()}"
        ApplicationManager.getApplication().invokeAndWait {
            ApplicationManager.getApplication().runWriteAction {
                for (module in ModuleManager.getInstance(project).modules) {
                    val model = ModuleRootManager.getInstance(module).modifiableModel
                    val ext = model.getModuleExtension(CompilerModuleExtension::class.java)
                    if (ext == null) {
                        model.dispose()
                        continue
                    }
                    val needsUpdate = ext.isCompilerOutputPathInherited ||
                        ext.compilerOutputUrl != outputUrl ||
                        ext.compilerOutputUrlForTests != outputUrl
                    if (needsUpdate) {
                        ext.inheritCompilerOutputPath(false)
                        ext.setCompilerOutputPath(outputUrl)
                        ext.setCompilerOutputPathForTests(outputUrl)
                        model.commit()
                        log("Set compiler output to: $outputPath")
                    } else {
                        model.dispose()
                    }
                }
            }
            // Persist .iml so disk matches Project Structure (inherit=false + WEB-INF/classes).
            try {
                com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().saveAllDocuments()
                com.intellij.ide.SaveAndSyncHandler.getInstance().scheduleProjectSave(project)
            } catch (e: Exception) {
                log("configureCompilerOutput: scheduleProjectSave failed: ${e.message}")
            }
        }
    }

    private fun buildProjectAndWait(server: TomcatServer) {
        log("Building project before server start...")
        val latch = CountDownLatch(1)
        var buildSuccess = false
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) { latch.countDown(); return@invokeLater }
            CompilerManager.getInstance(project).make(project,
                ModuleManager.getInstance(project).modules
            ) { aborted, errors, _, _ ->
                buildSuccess = !aborted && errors == 0
                if (!buildSuccess) log("Build had $errors error(s). Server will start with existing classes.")
                latch.countDown()
            }
        }
        latch.await(120, TimeUnit.SECONDS)
        if (buildSuccess) log("Project build completed successfully.")
    }

    /**
     * Pre-start setup before launching Tomcat. server.xml is handled afterwards by
     * [patchDeploymentConfigs] (install.xml → server.xml.orig → server.xml → webapp copy).
     */
    /**
     * Eclipse launch parity, run before the usual pre-start setup on Start and Debug:
     * 1. zide config repo sync (never blocks),
     * 2. pre-launch ANT hook `hooks.preservicelaunch.all.calltasks` (failure aborts the launch).
     * Returns false to abort the launch.
     */
    private fun prepareLaunch(server: TomcatServer): Boolean {
        val projectPath = project.basePath ?: return true
        if (ZideSettingsState.getInstance().zideRepoSyncOnStart) {
            ZideConfigRepoService.syncBeforeLaunch(projectPath)?.let { log(it) }
        }

        val hook = PreLaunchHookRunner.run(project, server, consoleView) { log(it) }
        if (!hook.ok) {
            val message = hook.message ?: "Pre-launch hook failed — server not started"
            logError(message)
            NotificationUtil.error(project, message)
            return false
        }
        return true
    }

    fun runPreStartSetup(server: TomcatServer) {
        log("--- Pre-start setup ---")
        configureProjectLibraries(server)
        configureCompilerOutputForDeployment(server)
        buildProjectAndWait(server)
        cleanTomcatWorkDirectory(server)
        runPostZideDeployScript(server)
        log("--- Pre-start setup complete ---")
    }

    fun startServer(server: TomcatServer) {
        val script = ShellUtil.catalinaScript(server.path)
        if (!script.exists()) {
            NotificationUtil.error(project, "Startup script not found at $script")
            return
        }

        NotificationUtil.info(project, "Starting Tomcat server: ${server.name}...")

        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            consoleView?.clear()

            syncPortFromZideProperties(server)
            if (!ensurePortFree(server, "start")) return@executeOnPooledThread

            if (!prepareLaunch(server)) return@executeOnPooledThread
            runPreStartSetup(server)
            if (!patchDeploymentConfigs(server)) return@executeOnPooledThread

            log("======================================")
            log("Starting Tomcat server: ${server.name}")
            log("Script path: $script")
            log("Port: ${server.port}")
            log("======================================")

            val env = buildCatalinaEnvVars(server) ?: return@executeOnPooledThread
            val exportChain = ShellUtil.buildExportChain(env)
            val command = ShellUtil.buildShellCommand(
                *exportChain.toTypedArray(),
                "&&", "chmod", "+x", "\"$script\"",
                "&&", "sh", "\"$script\"", "run"
            )

            com.zoho.dzide.util.ProcessUtil.executeStreaming(
                command = command,
                workingDir = server.path,
                onStdout = { consoleView?.print(it, ConsoleViewContentType.NORMAL_OUTPUT) },
                onStderr = { if (!shouldSuppressStderr(it)) consoleView?.print(it, ConsoleViewContentType.ERROR_OUTPUT) },
                onExit = { exitCode ->
                    serverProcesses.remove(server.id)
                    log("Server process exited with code: $exitCode")
                    serverProvider.updateServer(server.id, mapOf("status" to "stopped"))
                    log("Server ${server.name} stopped.")
                    NotificationUtil.info(project, "Tomcat server ${server.name} stopped.")
                }
            ).also { handler ->
                serverProcesses[server.id] = handler
                // Wait for port to confirm startup
                Thread {
                    val running = PortUtil.waitForPort(server.port, 45000)
                    if (running) {
                        serverProvider.updateServer(server.id, mapOf("status" to "running"))
                        log("Server ${server.name} started successfully!")
                        NotificationUtil.info(project, "Tomcat server ${server.name} started successfully!")
                    } else {
                        logError("Server ${server.name} failed to start - no process on port ${server.port}")
                        NotificationUtil.error(project, "Server ${server.name} failed to start.")
                    }
                }.start()
            }
        }
    }

    fun startServerInDebug(server: TomcatServer, debugPort: Int) {
        val script = ShellUtil.catalinaScript(server.path)
        if (!script.exists()) {
            throw IllegalStateException("Startup script not found at $script")
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            consoleView?.clear()

            syncPortFromZideProperties(server)
            if (!ensurePortFree(server, "debug start")) return@executeOnPooledThread

            if (PortUtil.isPortInUse(debugPort)) {
                logError("Debug port $debugPort is already in use.")
                NotificationUtil.error(project, "Debug port $debugPort is already in use.")
                return@executeOnPooledThread
            }

            if (!prepareLaunch(server)) return@executeOnPooledThread
            runPreStartSetup(server)
            if (!patchDeploymentConfigs(server)) return@executeOnPooledThread

            log("======================================")
            log("Starting Tomcat server in debug mode: ${server.name}")
            log("HTTP port: ${server.port}, Debug port: $debugPort")
            log("======================================")

            val env = buildCatalinaEnvVars(server, debugPort) ?: return@executeOnPooledThread
            val exportChain = ShellUtil.buildExportChain(env)
            val command = ShellUtil.buildShellCommand(
                *exportChain.toTypedArray(),
                "&&", "chmod", "+x", "\"$script\"",
                "&&", "sh", "\"$script\"", "jpda", "run"
            )

            com.zoho.dzide.util.ProcessUtil.executeStreaming(
                command = command,
                workingDir = server.path,
                onStdout = { consoleView?.print(it, ConsoleViewContentType.NORMAL_OUTPUT) },
                onStderr = { if (!shouldSuppressStderr(it)) consoleView?.print(it, ConsoleViewContentType.ERROR_OUTPUT) },
                onExit = { _ ->
                    serverProcesses.remove(server.id)
                    serverProvider.updateServer(server.id, mapOf("status" to "stopped"))
                    log("Server ${server.name} (debug) stopped.")
                    NotificationUtil.info(project, "Tomcat server ${server.name} stopped.")
                }
            ).also { handler ->
                serverProcesses[server.id] = handler
                // Only wait for HTTP port — do NOT open a raw TCP socket to the debug port.
                // JDWP interprets any non-handshake connection as a failed debugger attach and
                // kills the listener, causing "handshake failed" for the real debugger.
                Thread {
                    val httpRunning = PortUtil.waitForPort(server.port, 45000)
                    if (httpRunning) {
                        serverProvider.updateServer(server.id, mapOf("status" to "running", "debugPort" to debugPort))
                        log("Server ${server.name} started in debug mode. Debug port: $debugPort")
                    } else {
                        logError("Server ${server.name} failed to start — HTTP port ${server.port} not responding.")
                    }
                }.start()
            }
        }
    }

    fun stopServer(server: TomcatServer) {
        // Always tear down IDE debug session / temp run config first, even if HTTP
        // port already looks free (zombie JDWP / Remote Debug tab after a crash).
        disconnectDebugSession(server)
        removeDebugRunConfig(server)

        val owner = portOwner(server)
        if (owner != PortOwnership.Owner.ThisServer) {
            log("Server ${server.name} is not running on port ${server.port}")
            if (owner is PortOwnership.Owner.Other) {
                log("Port ${server.port} is used by ${owner.description} — another server; left running.")
            }
            // Still clear a leftover JDWP listener of this server's own Tomcat
            val dp = server.debugPort
            if (dp != null && dp > 0 && PortOwnership.isOwnedBy(dp, server.path)) {
                log("HTTP port free but debug port $dp still held by this server's Tomcat — force killing")
                forceKillByPort(dp, server)
            }
            NotificationUtil.warn(project, "Server ${server.name} is not running!")
            serverProcesses.remove(server.id)
            serverProvider.updateServer(server.id, mapOf("status" to "stopped", "debugPort" to null))
            return
        }

        log("======================================")
        log("Stopping Tomcat server: ${server.name}")
        log("======================================")
        NotificationUtil.info(project, "Stopping Tomcat server: ${server.name}...")

        val handler = serverProcesses.remove(server.id)
        if (handler != null && !handler.isProcessTerminated) {
            handler.destroyProcess()
            log("Destroyed foreground Tomcat process for ${server.name}.")
        } else {
            // Fallback: use catalina.sh stop if we don't have the process handle
            val script = ShellUtil.catalinaScript(server.path)
            if (!script.exists()) {
                NotificationUtil.error(project, "Shutdown script not found at $script")
                return
            }
            log("No attached process found. Falling back to catalina.sh stop.")
            val command = ShellUtil.buildShellCommand(
                "export", "CATALINA_PID=pid.file",
                "&&", "chmod", "+x", "\"$script\"",
                "&&", "sh", "\"$script\"", "stop", "-force"
            )
            com.zoho.dzide.util.ProcessUtil.executeStreaming(
                command = command,
                workingDir = server.path,
                onStdout = { log(it) },
                onStderr = { logError("STDERR: $it") },
                onExit = { _ -> }
            )
        }

        // Verify shutdown, fallback to lsof + kill if still running
        val debugPort = server.debugPort
        Thread {
            // Poll until the HTTP port is free instead of sleeping a fixed 3s.
            // A fixed sleep caused the background thread to fire after a new server
            // had already started on restart, killing the new process's debug port.
            val maxWait = 15_000L
            val interval = 300L
            var waited = 0L
            while (waited < maxWait && isServerRunning(server)) {
                Thread.sleep(interval)
                waited += interval
            }

            // Only this server's own Tomcat counts: another project may legitimately hold the same port.
            var stillRunning = isServerRunning(server)
            if (stillRunning) {
                // destroyProcess() failed — server is stubborn, force-kill by port
                log("Server still running on port ${server.port}. Attempting force kill via lsof...")
                forceKillByPort(server.port, server)
                Thread.sleep(2000)
                stillRunning = isServerRunning(server)

                // Only clean up the debug port when the HTTP port also needed force-killing.
                // If destroyProcess() worked cleanly both ports are already free (same JVM).
                // Checking unconditionally was what killed a new debug server on restart.
                if (debugPort != null && debugPort > 0 && PortUtil.isPortInUse(debugPort)) {
                    log("Force-killing debug port $debugPort for ${server.name}")
                    forceKillByPort(debugPort, server)
                }
            }

            if (!stillRunning) {
                serverProvider.updateServer(server.id, mapOf("status" to "stopped", "debugPort" to null))
                log("Server ${server.name} stopped successfully!")
                NotificationUtil.info(project, "Tomcat server ${server.name} stopped successfully!")
            } else {
                serverProvider.updateServer(server.id, mapOf("status" to "running"))
                logError("Server ${server.name} could not be stopped on port ${server.port}")
                NotificationUtil.error(project, "Failed to stop server ${server.name}. Manual intervention required.")
            }
        }.start()
    }

    private fun disconnectDebugSession(server: TomcatServer) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            try {
                val debuggerManager = com.intellij.debugger.DebuggerManagerEx.getInstanceEx(project)
                for (session in debuggerManager.sessions) {
                    if (session.sessionName.contains(server.name, ignoreCase = true)) {
                        session.xDebugSession?.stop()
                        log("Disconnected debug session: ${session.sessionName}")
                    }
                }
            } catch (ex: Exception) {
                logError("Failed to disconnect debug session: ${ex.message}")
            }
        }
    }

    private fun removeDebugRunConfig(server: TomcatServer) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            try {
                val runManager = RunManager.getInstance(project)
                val configName = "Debug ${server.name}"
                runManager.allSettings
                    .filter { it.name == configName && it.isTemporary }
                    .forEach {
                        runManager.removeConfiguration(it)
                        log("Removed temporary debug run config: $configName")
                    }
            } catch (ex: Exception) {
                logError("Failed to remove debug run config: ${ex.message}")
            }
        }
    }

    /**
     * Force-kills only the process listening on [port] that is [server]'s own Tomcat (`catalina.base`
     * = server folder). Never another project's Tomcat, and never clients merely connected to the port.
     */
    private fun forceKillByPort(port: Int, server: TomcatServer) {
        try {
            val pids = PortOwnership.ownedListenerPids(port, server.path)
            if (pids.isEmpty()) {
                log("No Tomcat process of ${server.name} is listening on port $port; nothing to kill")
                return
            }
            for (pid in pids) {
                log("Killing PID $pid on port $port")
                com.zoho.dzide.util.ProcessUtil.executeCapturing(
                    command = listOf("kill", "-9", pid),
                    timeoutMs = 5000
                )
            }
            log("Force kill sent for PIDs: ${pids.joinToString(", ")}")
        } catch (ex: Exception) {
            logError("Force kill failed: ${ex.message}")
        }
    }

    /**
     * Who holds [server]'s HTTP port. An attached, live process started by this plugin counts as this
     * server even before the port is bound. Another project's Tomcat on the same port is [PortOwnership.Owner.Other].
     */
    fun portOwner(server: TomcatServer): PortOwnership.Owner {
        val handler = serverProcesses[server.id]
        if (handler != null && !handler.isProcessTerminated) return PortOwnership.Owner.ThisServer
        return PortOwnership.ownerOf(server.port, server.path)
    }

    /** True only when this server's own Tomcat is running (not merely "something uses its port"). */
    fun isServerRunning(server: TomcatServer): Boolean = portOwner(server) == PortOwnership.Owner.ThisServer

    /** Polls until this server's own Tomcat is gone; true when stopped within [timeoutMs]. */
    fun waitUntilStopped(server: TomcatServer, timeoutMs: Long = 15_000L, intervalMs: Long = 500L): Boolean {
        var waited = 0L
        while (waited < timeoutMs && isServerRunning(server)) {
            Thread.sleep(intervalMs)
            waited += intervalMs
        }
        return !isServerRunning(server)
    }

    /**
     * `server.port` was copied from `ZIDE.HTTP_PORT` when the server was registered; follow later edits
     * made in Deployment Properties so port checks look at the port Tomcat will actually use.
     */
    fun syncPortFromZideProperties(server: TomcatServer) {
        val projectPath = project.basePath ?: return
        val serviceKey = server.zideServiceKey ?: return
        val props = ZideConfigParser.readZideConfig(projectPath)?.properties ?: return
        if (props.serviceKey != serviceKey) return
        val port = props.properties["ZIDE.HTTP_PORT"]?.trim()?.toIntOrNull() ?: return
        if (port !in 1..65535 || port == server.port) return
        log("HTTP port for ${server.name}: ${server.port} → $port (ZIDE.HTTP_PORT)")
        serverProvider.updateServer(server.id, mapOf("port" to port))
        server.port = port
    }

    /**
     * Before Start/Debug: free port → go; this server's own Tomcat → stop it first; another process
     * (e.g. a different project's Tomcat on the same default port) → refuse and say who holds it.
     */
    private fun ensurePortFree(server: TomcatServer, actionLabel: String): Boolean {
        when (val owner = portOwner(server)) {
            PortOwnership.Owner.Free -> return true
            is PortOwnership.Owner.Other -> {
                val message = "Port ${server.port} is in use by ${owner.description}. " +
                    "Stop that server or change this project's Http Port in Deployment Properties."
                logError(message)
                NotificationUtil.error(project, message)
                return false
            }
            PortOwnership.Owner.ThisServer -> {
                log("Server ${server.name} is already running on port ${server.port}. Stopping before $actionLabel...")
                stopServer(server)
                if (!waitUntilStopped(server)) {
                    logError("Server did not stop within 15s. Cannot $actionLabel.")
                    NotificationUtil.error(project, "Server ${server.name} did not stop. Cannot $actionLabel.")
                    return false
                }
                return true
            }
        }
    }

    fun refreshAllServerStatus() {
        log("Refreshing status for all servers...")
        for (server in serverProvider.getServers()) {
            val isRunning = isServerRunning(server)
            val newStatus = if (isRunning) "running" else "stopped"
            if (server.status != newStatus) {
                log("${server.name}: Status updated from ${server.status} to $newStatus")
                serverProvider.updateServer(server.id, mapOf("status" to newStatus))
            } else {
                log("${server.name}: Status confirmed as ${server.status}")
            }
        }
        log("Status refresh completed.")
    }

    fun deployWarFile(server: TomcatServer, warFile: String, contextPath: String) {
        val webappsDir = Path.of(server.path, "webapps")
        val normalized = normalizeContextPath(contextPath)
        val deployedDir = webappsDir.resolve(normalized)
        val targetWarName = if (normalized == "ROOT") "ROOT.war" else "$normalized.war"
        val targetWarFile = webappsDir.resolve(targetWarName)

        log("Deploying ${Path.of(warFile).fileName} to ${server.name} as $targetWarName")
        NotificationUtil.info(project, "Deploying application to ${server.name}...")

        if (deployedDir.exists()) {
            deployedDir.toFile().deleteRecursively()
        }
        Files.deleteIfExists(targetWarFile)
        Files.copy(Path.of(warFile), targetWarFile, StandardCopyOption.REPLACE_EXISTING)

        NotificationUtil.info(project, "Deployment completed on ${server.name}.")
    }

    @Suppress("UNUSED_PARAMETER")
    fun runProjectOnServer(
        server: TomcatServer,
        projectPath: String,
        contextPath: String,
        preferredWarFilePath: String?
    ): String? {
        val warFile = resolveConfiguredWarFile(preferredWarFilePath)
        val isRunning = isServerRunning(server)

        if (warFile != null) {
            deployWarFile(server, warFile, contextPath)
        } else {
            log("No WAR configured for ${server.name}. Proceeding without deployment.")
        }

        if (!isRunning) {
            startServer(server)
        }
        return warFile
    }

    @Suppress("UNUSED_PARAMETER")
    fun debugProjectOnServer(
        server: TomcatServer,
        projectPath: String,
        contextPath: String,
        preferredWarFilePath: String?
    ): Int? {
        val debugPort = PortUtil.findAvailablePort(server.debugPort ?: 5005)
        val warFile = resolveConfiguredWarFile(preferredWarFilePath)

        if (warFile != null) {
            deployWarFile(server, warFile, contextPath)
        } else {
            log("No WAR configured for ${server.name}. Proceeding with debug start without deployment.")
        }

        val isRunning = isServerRunning(server)
        if (!isRunning) {
            startServerInDebug(server, debugPort)
        } else {
            val debugActive = PortUtil.isPortInUse(debugPort)
            if (!debugActive) {
                stopServer(server)
                Thread.sleep(2000)
                startServerInDebug(server, debugPort)
            } else {
                serverProvider.updateServer(server.id, mapOf("debugPort" to debugPort))
            }
        }
        return debugPort
    }

    private fun resolveConfiguredWarFile(preferredWarFilePath: String?): String? {
        if (preferredWarFilePath != null && Path.of(preferredWarFilePath).exists()) {
            log("Using saved WAR path: $preferredWarFilePath")
            return preferredWarFilePath
        }
        if (preferredWarFilePath != null && !Path.of(preferredWarFilePath).exists()) {
            NotificationUtil.warn(project, "Configured WAR file path is no longer valid. Continuing without deployment.")
        }
        return null
    }

    override fun dispose() {
        serverProcesses.values.forEach { handler ->
            if (!handler.isProcessTerminated) {
                handler.destroyProcess()
            }
        }
        for (server in serverProvider.getServers()) {
            if (server.status == "running" && PortUtil.isPortInUse(server.port)) {
                forceKillByPort(server.port, server)
            }
        }
        serverProcesses.clear()
    }

    companion object {
        fun getInstance(project: Project): TomcatManager =
            project.getService(TomcatManager::class.java)
    }
}
