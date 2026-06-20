package com.headout.ghostrun.plugin.ui

import com.headout.ghostrun.plugin.model.ReplaySession
import com.headout.ghostrun.trace.JsonValue
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.Color
import java.awt.Font
import java.awt.Graphics
import java.awt.Rectangle
import java.util.Collections
import java.util.WeakHashMap

/**
 * Drives the editor for replay: opens the current frame's source file, highlights the executing line,
 * colors the current branch's edges (green taken / grey road-not-taken), and — like a debugger —
 * renders the frame's captured variable values as a grey inlay at the end of the executing line.
 * All operations run on the EDT. [clear] removes every highlighter and inlay (used on step + on Stop).
 */
class SourceHighlighter(
    private val project: Project,
    /** Invoked when the user clicks a line in an editor we drive — used to pop up expandable values. */
    private val onLineClicked: (Editor, Int) -> Unit = { _, _ -> },
) {

    private val highlighters = mutableListOf<RangeHighlighter>()
    private val inlays = mutableListOf<Inlay<*>>()
    private var lastEditor: Editor? = null
    private val hookedEditors: MutableSet<Editor> = Collections.newSetFromMap(WeakHashMap())

    fun show(session: ReplaySession) {
        val frame = session.currentFrame
        val vFile = findFile(frame.sourceFile) ?: return
        val line0 = (frame.line - 1).coerceAtLeast(0)
        val editor = FileEditorManager.getInstance(project)
            .openTextEditor(OpenFileDescriptor(project, vFile, line0, 0), true) ?: return

        clear()
        lastEditor = editor
        hookClicks(editor)
        val markup = editor.markupModel

        if (line0 < editor.document.lineCount) {
            highlighters += markup.addLineHighlighter(line0, HighlighterLayer.SELECTION + 50, bg(CURRENT_LINE))
            addValueInlay(editor, line0, inlayText(session))
        }

        val branch = session.branchForCurrentFrame()
        if (branch != null && session.cfg != null) {
            session.edgesFor(branch).forEach { edge ->
                val node = session.cfg.nodeById(edge.toNodeId) ?: return@forEach
                if (node.sourceFile != vFile.name) return@forEach
                val edgeLine = (node.startLine - 1).coerceAtLeast(0)
                if (edgeLine < editor.document.lineCount) {
                    highlighters += markup.addLineHighlighter(
                        edgeLine, HighlighterLayer.SELECTION + 40, bg(if (edge.taken) TAKEN else UNTAKEN),
                    )
                }
            }
        }

        editor.caretModel.moveToOffset(editor.document.getLineStartOffset(line0))
        editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
    }

    /** Remove all replay decorations. Called on every step and when replay is stopped. */
    fun clear() {
        val markup = lastEditor?.markupModel
        highlighters.forEach { runCatching { markup?.removeHighlighter(it) } }
        highlighters.clear()
        inlays.forEach { runCatching { Disposer.dispose(it) } }
        inlays.clear()
    }

    /** Register one click listener per editor (once) so clicking a line opens the values popup. */
    private fun hookClicks(editor: Editor) {
        if (!hookedEditors.add(editor)) return
        editor.addEditorMouseListener(object : EditorMouseListener {
            override fun mouseClicked(event: EditorMouseEvent) {
                val line0 = editor.xyToLogicalPosition(event.mouseEvent.point).line
                onLineClicked(editor, line0)
            }
        })
    }

    private fun addValueInlay(editor: Editor, line0: Int, text: String) {
        if (text.isEmpty()) return
        val offset = editor.document.getLineEndOffset(line0)
        editor.inlayModel.addAfterLineEndElement(offset, true, ValueInlayRenderer(text))?.let { inlays += it }
    }

    /** Compact "name=value" digest of the frame's locals (+ the deciding values on a branch frame). */
    private fun inlayText(session: ReplaySession): String {
        val values = LinkedHashMap<String, JsonValue>()
        session.currentFrame.locals.forEach { (k, v) -> values[k] = v }
        session.branchForCurrentFrame()?.drivenBy?.forEach { (k, v) -> values.putIfAbsent(k, v) }
        if (values.isEmpty()) return ""
        val rendered = values.entries.joinToString("   ") { (k, v) -> "$k = ${render(v)}" }
        return "  " + rendered.take(160) + if (rendered.length > 160) " …" else ""
    }

    private fun render(value: JsonValue): String = when (value) {
        is JsonObject -> "{${value.size}}"
        is JsonArray -> "[${value.size}]"
        is JsonPrimitive -> if (value.isString) "\"${value.content}\"" else value.content
        else -> value.toString()
    }

    private fun findFile(name: String): VirtualFile? =
        ReadAction.compute<VirtualFile?, RuntimeException> {
            FilenameIndex.getVirtualFilesByName(name, GlobalSearchScope.allScope(project)).firstOrNull()
        }

    private fun bg(color: Color) = TextAttributes().apply { backgroundColor = color }

    /** Renders the captured values as a grey, italic end-of-line hint — the debugger-style inline value. */
    private class ValueInlayRenderer(private val text: String) : EditorCustomElementRenderer {
        private fun font(editor: Editor): Font = editor.colorsScheme.getFont(EditorFontType.ITALIC)

        override fun calcWidthInPixels(inlay: Inlay<*>): Int {
            val fm = inlay.editor.contentComponent.getFontMetrics(font(inlay.editor))
            return fm.stringWidth(text) + JBUI.scale(14)
        }

        override fun paint(inlay: Inlay<*>, g: Graphics, targetRegion: Rectangle, textAttributes: TextAttributes) {
            val editor = inlay.editor
            val fm = editor.contentComponent.getFontMetrics(font(editor))
            g.font = font(editor)
            g.color = INLAY_COLOR
            g.drawString(text, targetRegion.x + JBUI.scale(7), targetRegion.y + fm.ascent)
        }
    }

    companion object {
        private val CURRENT_LINE = JBColor(Color(0xFFF3C4), Color(0x514B2E))
        private val TAKEN = JBColor(Color(0xCFF5D8), Color(0x294B31))
        private val UNTAKEN = JBColor(Color(0xE6E6E6), Color(0x3A3D3F))
        private val INLAY_COLOR = JBColor(Color(0x808080), Color(0x8C8C8C))
    }
}
