package com.headout.ghostrun.plugin.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.openapi.wm.ToolWindowManager
import java.util.function.Supplier

/**
 * Shared opener for the GhostRun replay tool window. Registers it programmatically if the declarative
 * `<toolWindow>` extension didn't take (robust against IDE plugin-descriptor caching), then optionally
 * loads a requestId. Reused by the Tools action and the `jetbrains://` protocol handler.
 */
object GhostRunToolWindow {
    const val ID = "GhostRun"

    fun openAndLoad(project: Project, requestId: String? = null) {
        val manager = ToolWindowManager.getInstance(project)
        val toolWindow = manager.getToolWindow(ID)
            ?: manager.registerToolWindow(ID) {
                anchor = ToolWindowAnchor.BOTTOM
                canCloseContent = false
                icon = AllIcons.Toolwindows.ToolWindowDebugger
                stripeTitle = Supplier { "GhostRun" }
            }
        if (toolWindow.contentManager.contentCount == 0) {
            ReplayToolWindowFactory().createToolWindowContent(project, toolWindow)
        }
        toolWindow.activate {
            if (!requestId.isNullOrBlank()) panelOf(toolWindow)?.loadRequest(requestId)
        }
    }

    private fun panelOf(toolWindow: ToolWindow): ReplayPanel? =
        toolWindow.contentManager.contents.firstOrNull()?.component as? ReplayPanel
}
