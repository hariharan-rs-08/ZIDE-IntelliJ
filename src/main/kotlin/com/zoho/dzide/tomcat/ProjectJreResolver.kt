package com.zoho.dzide.tomcat

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.JavaSdkType
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VfsUtilCore
import com.zoho.dzide.zide.ZideConfigParser
import java.nio.file.Path
import kotlin.io.path.exists

/**
 * The Project SDK is the single place to choose the Java version Tomcat runs on.
 * It is mirrored into `.zide_resources/service.xml` as `ZIDE.PROJECT_JRE_HOME`
 * (the key Eclipse ZIDE uses) and exported as JRE_HOME / JAVA_HOME at Start and Debug.
 */
object ProjectJreResolver {

    const val PROPERTY = "ZIDE.PROJECT_JRE_HOME"

    private val log = Logger.getInstance(ProjectJreResolver::class.java)

    /**
     * SDK of the module whose content root contains the project directory (the webapp module),
     * else the Project SDK. Only Java SDKs count. Returns its home path, or null.
     */
    fun resolveSdkHome(project: Project): String? {
        if (project.isDisposed) return null
        return ReadAction.compute<String?, RuntimeException> {
            val basePath = project.basePath
            val moduleSdk = basePath?.let { findOwningModuleSdk(project, it) }
            val sdk = moduleSdk ?: ProjectRootManager.getInstance(project).projectSdk
            sdk?.takeIf { it.sdkType is JavaSdkType }?.homePath?.trim()?.ifEmpty { null }
        }
    }

    private fun findOwningModuleSdk(project: Project, basePath: String): Sdk? {
        val base = Path.of(basePath).normalize()
        for (module in ModuleManager.getInstance(project).modules) {
            val roots = ModuleRootManager.getInstance(module)
            val owns = roots.contentRoots.any { root ->
                val rootPath = VfsUtilCore.virtualToIoFile(root).toPath().normalize()
                base.startsWith(rootPath)
            }
            if (owns) return roots.sdk
        }
        return null
    }

    /**
     * Writes the resolved SDK home to service.xml when it differs from the stored value.
     * No SDK, or no `.zide_resources/service.xml` → nothing is written.
     * Returns the new value when it changed, else null.
     */
    fun syncToServiceXml(project: Project): String? {
        val projectPath = project.basePath ?: return null
        if (!Path.of(projectPath, ".zide_resources", "service.xml").exists()) return null
        val home = resolveSdkHome(project) ?: return null
        val stored = ZideConfigParser.readServiceProperty(projectPath, PROPERTY)?.trim()
        if (stored == home) return null
        return try {
            ZideConfigParser.setServiceProperty(projectPath, PROPERTY, home)
            log.info("Synced $PROPERTY from Project SDK: '$stored' -> '$home'")
            home
        } catch (e: Exception) {
            log.warn("Failed to write $PROPERTY to service.xml", e)
            null
        }
    }

    /** `ZIDE.PROJECT_JRE_HOME` as stored in service.xml, or null when blank/absent. */
    fun storedJreHome(projectPath: String): String? =
        ZideConfigParser.readServiceProperty(projectPath, PROPERTY)?.trim()?.ifEmpty { null }

    /** True when [home] contains a runnable `bin/java` (or `bin/java.exe`). */
    fun isValidJavaHome(home: String): Boolean {
        val bin = Path.of(home, "bin")
        return bin.resolve("java").exists() || bin.resolve("java.exe").exists()
    }

    /**
     * True when `<tomcat>/bin/setenv.sh` assigns JRE_HOME or JAVA_HOME on a non-comment line.
     * setenv.sh is sourced by catalina.sh after our exports, so it would override the Project SDK.
     */
    fun setenvOverridesJava(tomcatPath: String): Boolean {
        val setenv = Path.of(tomcatPath, "bin", "setenv.sh")
        if (!setenv.exists()) return false
        val assign = Regex("""^\s*(export\s+)?(JRE_HOME|JAVA_HOME)\s*=""")
        return try {
            setenv.toFile().readLines().any { line ->
                !line.trimStart().startsWith("#") && assign.containsMatchIn(line)
            }
        } catch (_: Exception) {
            false
        }
    }
}
