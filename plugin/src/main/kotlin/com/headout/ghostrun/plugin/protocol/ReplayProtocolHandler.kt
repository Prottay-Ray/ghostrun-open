package com.headout.ghostrun.plugin.protocol

import com.headout.ghostrun.plugin.ui.GhostRunToolWindow
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.WindowManager
import com.intellij.openapi.application.JBProtocolCommand

/**
 * Handles `jetbrains://idea/ghostrun-replay?requestId=...` — opens the GhostRun tool window and loads
 * the trace. Lets a teammate drop a requestId link in Slack; clicking it opens the replay in the IDE.
 */
class ReplayProtocolHandler : JBProtocolCommand("ghostrun-replay") {

    override suspend fun execute(target: String?, parameters: Map<String, String>, fragment: String?): String? {
        val requestId = parameters["requestId"]?.takeIf { it.isNotBlank() }
            ?: return "GhostRun: missing 'requestId' parameter"
        val project = focusedOrFirstProject()
            ?: return "GhostRun: open a project first, then click the link again"

        ApplicationManager.getApplication().invokeLater {
            GhostRunToolWindow.openAndLoad(project, requestId)
        }
        return null // success
    }

    private fun focusedOrFirstProject() = ProjectManager.getInstance().openProjects
        .let { projects -> projects.firstOrNull { WindowManager.getInstance().getFrame(it)?.isActive == true } ?: projects.firstOrNull() }
}
