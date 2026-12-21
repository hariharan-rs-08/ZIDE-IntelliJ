package com.zoho.dzide.tomcat

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener

/**
 * Project Structure → SDK change → mirror the SDK home into service.xml `ZIDE.PROJECT_JRE_HOME`.
 * rootsChanged fires often; [ProjectJreResolver.syncToServiceXml] only writes when the value differs.
 */
class ProjectSdkSyncListener(private val project: Project) : ModuleRootListener {

    override fun rootsChanged(event: ModuleRootEvent) {
        if (project.isDisposed) return
        ApplicationManager.getApplication().executeOnPooledThread {
            if (!project.isDisposed) ProjectJreResolver.syncToServiceXml(project)
        }
    }
}
