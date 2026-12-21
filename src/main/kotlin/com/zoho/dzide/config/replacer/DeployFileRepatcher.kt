package com.zoho.dzide.config.replacer

import com.intellij.openapi.diagnostic.Logger
import com.zoho.dzide.zide.DeploymentConfigPatcher
import com.zoho.dzide.zide.ZideConfigParser
import java.io.File
import java.nio.file.Path

/**
 * After deploy sync copies a project file over its deployment copy, the replacements applied at
 * launch / Update Deployment (install.xml, install.properties, DB recipe, or the hardcoded patcher)
 * are lost for that file. This re-applies them to that one file only, regardless of ZIDE.DO_REPLACE.
 * Same install.xml-vs-fallback choice as TomcatManager.applyConfigReplacements.
 */
object DeployFileRepatcher {

    private val log = Logger.getInstance(DeployFileRepatcher::class.java)

    /** Returns log lines describing what was re-applied; empty when the file has no replacement rules. */
    fun reapply(projectPath: String, file: Path): List<String> {
        val zideConfig = ZideConfigParser.readZideConfig(projectPath) ?: return emptyList()
        val serviceProps = zideConfig.service?.properties ?: return emptyList()
        val zideProps = zideConfig.properties?.properties ?: emptyMap()
        val deploymentFolder = serviceProps["ZIDE.DEPLOYMENT_FOLDER"] ?: return emptyList()
        if (serviceProps["ZIDE.PARENT_SERVICE"].isNullOrBlank()) return emptyList()

        val target = file.toFile()
        val hasInstallXml = ConfigReplacerRunner.resolveInstallXml(projectPath, serviceProps) != null

        val result = try {
            ConfigReplacerRunner.run(
                projectPath = projectPath,
                deploymentFolder = deploymentFolder,
                serviceProps = serviceProps,
                zideProps = zideProps,
                branch = serviceProps["ZIDE.REPOSITORY_TRUNK"] ?: "default",
                onlyFile = target
            )
        } catch (e: Exception) {
            log.warn("Re-apply replacements failed for $file", e)
            return listOf("Re-apply replacements failed for ${file.fileName}: ${e.message}")
        }
        if (result.applied) {
            return listOf("Re-applied config replacements to $file (${result.filesTouched} rule set(s))")
        }
        if (hasInstallXml) return emptyList()

        // No product recipe touched it: hardcoded fallback patcher, matched by file.
        val tomcatHome = ConfigReplacerRunner.resolveReplaceRoot(projectPath, serviceProps, deploymentFolder)
        val ctx = DeploymentConfigPatcher.buildPatchContext(serviceProps, zideProps, tomcatHome)
            ?: return emptyList()
        val webInf = Path.of(ctx.tomcatHome, "webapps", ctx.parentService, "WEB-INF")
        val patched = try {
            when {
                same(target, webInf.resolve("conf").resolve("configuration.properties")) ->
                    DeploymentConfigPatcher.patchConfigurationProperties(ctx)
                same(target, webInf.resolve("conf").resolve("Persistence").resolve("persistence-configurations.xml")) ->
                    DeploymentConfigPatcher.patchPersistenceConfig(ctx)
                same(target, webInf.resolve("security-properties.xml")) ->
                    DeploymentConfigPatcher.patchSecurityProperties(ctx)
                else -> return emptyList()
            }
        } catch (e: Exception) {
            log.warn("Fallback patch failed for $file", e)
            return listOf("Re-patch failed for ${file.fileName}: ${e.message}")
        }
        return if (patched) listOf("Re-applied deployment patch to $file") else emptyList()
    }

    private fun same(a: File, b: Path): Boolean = ConfigReplacerRunner.isSameFile(a, b.toFile())
}
