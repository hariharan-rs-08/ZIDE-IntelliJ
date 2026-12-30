package com.zoho.dzide.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.zoho.dzide.tomcat.TomcatManager
import com.zoho.dzide.util.NotificationUtil

class RestartServerAction : AnAction("Restart", "Restart Tomcat server", null) {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val server = ServerActionUtil.getSelectedServer(e) ?: return
        val manager = TomcatManager.getInstance(project)

        if (!manager.isServerRunning(server)) {
            // Not running (a port held by another project's Tomcat doesn't count) — just start;
            // Start reports the port conflict if there is one.
            manager.startServer(server)
            return
        }

        manager.stopServer(server)

        // Wait for stop to complete, then start
        Thread {
            val maxWait = 15_000L
            val interval = 500L
            var waited = 0L
            while (waited < maxWait && manager.isServerRunning(server)) {
                Thread.sleep(interval)
                waited += interval
            }
            if (!manager.isServerRunning(server)) {
                manager.startServer(server)
            } else {
                NotificationUtil.error(project, "Restart failed: server did not stop within ${maxWait / 1000}s")
            }
        }.start()
    }
}
