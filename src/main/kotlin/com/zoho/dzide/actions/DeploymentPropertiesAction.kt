package com.zoho.dzide.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.progress.ProgressManager
import com.zoho.dzide.model.TomcatServer
import com.zoho.dzide.tomcat.TomcatManager
import com.zoho.dzide.tomcat.TomcatServerProvider
import com.zoho.dzide.util.NotificationUtil
import com.zoho.dzide.util.PortOwnership
import com.zoho.dzide.zide.DeploymentPropertiesDialog
import com.zoho.dzide.zide.ZideConfigParser

class DeploymentPropertiesAction : AnAction("Deployment Properties", "Edit ZIDE deployment properties", null) {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return

        val projectPath = project.basePath ?: return
        ZideConfigParser.clearCache(projectPath)
        val zideConfig = ZideConfigParser.readZideConfig(projectPath)
        if (zideConfig == null) {
            NotificationUtil.error(project, "ZIDE configuration not found. Ensure .zide_resources/ exists with service.xml and zide_properties.xml.")
            return
        }

        val properties = zideConfig.properties ?: run {
            NotificationUtil.error(project, "Could not read zide_properties.xml.")
            return
        }

        val serviceKey = properties.serviceKey

        val serverProvider = TomcatServerProvider.getInstance(project)
        val tomcatManager = TomcatManager.getInstance(project)
        val servers = serverProvider.getServers()

        // Read-only only while THIS project's own Tomcat runs. A port held by another project's
        // Tomcat (same default 8080/8443) must not lock the dialog — changing the port is the fix.
        val owners: Map<TomcatServer, PortOwnership.Owner> = ProgressManager.getInstance()
            .runProcessWithProgressSynchronously<Map<TomcatServer, PortOwnership.Owner>, RuntimeException>(
                { servers.associateWith { tomcatManager.portOwner(it) } },
                "Checking Tomcat Server Status…",
                false,
                project
            )
        val serverRunning = owners.values.any { it == PortOwnership.Owner.ThisServer }
        val notice = when {
            serverRunning -> "The server is running. Stop it to change deployment properties."
            else -> owners.entries.firstOrNull { it.value is PortOwnership.Owner.Other }?.let { (server, owner) ->
                "Http Port ${server.port} is in use by ${(owner as PortOwnership.Owner.Other).description}. " +
                    "Change the Http Port (and Https Port) to run this project alongside it."
            }
        }

        val dialog = DeploymentPropertiesDialog(project, serviceKey, properties.properties, readOnly = serverRunning, notice = notice)

        if (dialog.showAndGet() && !serverRunning) {
            val updated = dialog.getUpdatedProperties()
            val changed = updated.filter { (key, value) -> properties.properties[key] != value }
            if (changed.isEmpty()) {
                NotificationUtil.info(project, "No changes to deployment properties.")
                return
            }

            ZideConfigParser.writePropertiesToXml(projectPath, serviceKey, changed)
            if (changed.containsKey("ZIDE.HTTP_PORT")) {
                ZideConfigParser.clearCache(projectPath)
                servers.forEach { tomcatManager.syncPortFromZideProperties(it) }
            }
            NotificationUtil.info(project, "Deployment properties updated successfully.")
        }
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }
}
