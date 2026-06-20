package com.headout.ghostrun.plugin.ui

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent

/** Tools-menu entry point: open the GhostRun replay tool window. */
class OpenGhostRunAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        GhostRunToolWindow.openAndLoad(project)
    }
}
