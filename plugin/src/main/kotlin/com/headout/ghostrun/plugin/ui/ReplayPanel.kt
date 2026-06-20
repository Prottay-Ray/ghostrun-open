package com.headout.ghostrun.plugin.ui

import com.headout.ghostrun.counterfactual.ForkOverride
import com.headout.ghostrun.counterfactual.ForkStatus
import com.headout.ghostrun.counterfactual.ForkStep
import com.headout.ghostrun.counterfactual.Forker
import com.headout.ghostrun.llm.TraceExplainer
import com.headout.ghostrun.plugin.data.LoadResult
import com.headout.ghostrun.plugin.data.PluginConfig
import com.headout.ghostrun.plugin.data.SourceVersionGuard
import com.headout.ghostrun.plugin.data.TraceLoader
import com.headout.ghostrun.plugin.model.BranchEdgeView
import com.headout.ghostrun.plugin.model.ReplaySession
import com.headout.ghostrun.seed.DemoPredicateRules
import com.headout.ghostrun.trace.BranchHit
import com.headout.ghostrun.trace.CallNode
import com.headout.ghostrun.trace.JsonValue
import com.headout.ghostrun.trace.Outcome
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.intellij.ui.JBColor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JSlider
import javax.swing.JTree
import javax.swing.event.TreeSelectionListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreeSelectionModel

/**
 * The GhostRun replay tool window: load a requestId, then step forward/back through the captured
 * frames with real values, branch coloring, a call-stack, and a branches panel. Backward stepping is
 * a headline capability — the buttons spell it out.
 */
class ReplayPanel(private val project: Project) : JPanel(BorderLayout()) {

    private val requestIdField = JBTextField(30)
    private val loadButton = JButton("Load")

    private val backButton = JButton("◀ Step Back")
    private val forwardButton = JButton("Step Forward ▶")
    private val stopButton = JButton("⏹ Stop")
    private val frameLabel = JBLabel("No trace loaded.")
    private val slider = JSlider()
    private val statusLabel = JBLabel(" ")

    private val varsTree = Tree(DefaultMutableTreeNode("locals"))
    private val callTree = Tree(DefaultMutableTreeNode("call stack"))
    private val branchesTree = Tree(DefaultMutableTreeNode("branches"))
    private val forkTree = Tree(DefaultMutableTreeNode("counterfactual"))
    private val tabs = JBTabbedPane()

    private val questionField = JBTextField(28)
    private val insightArea = JBTextArea(10, 60).apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
    private val insightProvider = JBLabel(" ")

    private val highlighter = SourceHighlighter(project) { editor, line0 -> onEditorLineClicked(editor, line0) }
    private var session: ReplaySession? = null
    private var forker: Forker? = null
    private var explainer: TraceExplainer? = null
    private var sliderGuard = false

    init {
        add(buildHeader(), BorderLayout.NORTH)
        add(buildBody(), BorderLayout.CENTER)
        add(statusLabel.apply { border = JBUI.Borders.empty(2, 6) }, BorderLayout.SOUTH)
        wireActions()
        setControlsEnabled(false)
        if (System.getenv("GHOSTRUN_DEMO_REQUEST_ID") != null) {
            requestIdField.text = System.getenv("GHOSTRUN_DEMO_REQUEST_ID")
        }
    }

    // ---- layout -------------------------------------------------------------

    private fun buildHeader(): JComponent {
        val top = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
            add(JBLabel("requestId:"))
            add(requestIdField)
            add(loadButton)
        }
        val controls = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
            add(backButton)
            add(forwardButton)
            add(stopButton)
            add(slider)
            add(frameLabel)
        }
        return JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createTitledBorder("GhostRun — time-travel replay")
            add(top)
            add(controls)
        }
    }

    private fun buildBody(): JComponent {
        listOf(varsTree, callTree, branchesTree, forkTree).forEach {
            it.selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
            it.isRootVisible = true
        }
        branchesTree.cellRenderer = BranchCellRenderer()
        varsTree.cellRenderer = VarsCellRenderer()
        forkTree.cellRenderer = ForkCellRenderer()

        // The editor is the IDE's own; this tool window hosts the inspector tabs.
        return tabs.apply {
            addTab("Variables", JBScrollPane(varsTree))
            addTab("Call stack", JBScrollPane(callTree))
            addTab("Branches", JBScrollPane(branchesTree))
            addTab("Counterfactual", buildForkPanel())
            addTab("Insight", buildInsightPanel())
        }
    }

    private fun buildInsightPanel(): JComponent {
        val controls = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
            add(JButton("Explain this request").apply { addActionListener { runInsight("Explaining") { e, s -> e.narrate(s.trace) } } })
            add(JButton("Root cause").apply { addActionListener { runInsight("Root cause") { e, s -> e.rootCause(s.trace) } } })
            add(JBLabel("   Ask:"))
            add(questionField)
            add(JButton("Ask").apply { addActionListener { askQuestion() } })
        }
        questionField.addActionListener { askQuestion() }
        val north = JPanel(BorderLayout()).apply {
            add(controls, BorderLayout.NORTH)
            add(insightProvider.apply { border = JBUI.Borders.empty(0, 8, 4, 0) }, BorderLayout.SOUTH)
        }
        return JPanel(BorderLayout()).apply {
            add(north, BorderLayout.NORTH)
            add(JBScrollPane(insightArea), BorderLayout.CENTER)
        }
    }

    private fun askQuestion() {
        val q = questionField.text.trim()
        if (q.isNotEmpty()) runInsight("Answering") { e, s -> e.answer(s.trace, q) }
    }

    /** Runs an LLM call off the EDT and shows the result in the Insight tab. */
    private fun runInsight(label: String, producer: (TraceExplainer, ReplaySession) -> String) {
        val s = session ?: return
        val e = explainer ?: return
        insightArea.text = "$label…"
        tabs.selectedIndex = tabs.indexOfTab("Insight").coerceAtLeast(0)
        object : Task.Backgroundable(project, "GhostRun: $label", false) {
            private var out = ""
            override fun run(indicator: ProgressIndicator) {
                out = runCatching { producer(e, s) }.getOrElse { "Error: ${it.message}" }
            }
            override fun onFinished() = ApplicationManager.getApplication().invokeLater {
                insightArea.text = out
                insightArea.caretPosition = 0
            }
        }.queue()
    }

    private fun buildForkPanel(): JComponent {
        val presets = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
            add(JBLabel("Fork the timeline:"))
            add(JButton("cardCountry → FR").apply { addActionListener { runFork(ForkOverride.CardCountry("FR")) } })
            add(JButton("amount → 0").apply { addActionListener { runFork(ForkOverride.Amount(0.0)) } })
            add(JButton("disable RISKIFIED_SHADOW_MODE_CALL").apply {
                addActionListener { runFork(ForkOverride.FeatureFlag("RISKIFIED_SHADOW_MODE_CALL", enabled = false)) }
            })
        }
        return JPanel(BorderLayout()).apply {
            add(presets, BorderLayout.NORTH)
            add(JBScrollPane(forkTree), BorderLayout.CENTER)
        }
    }

    // ---- actions ------------------------------------------------------------

    private fun wireActions() {
        loadButton.addActionListener { onLoad() }
        requestIdField.addActionListener { onLoad() }
        backButton.addActionListener { session?.let { if (it.stepBack()) Unit } }
        forwardButton.addActionListener { session?.let { if (it.stepForward()) Unit } }
        stopButton.addActionListener { stopReplay() }
        slider.addChangeListener {
            if (sliderGuard) return@addChangeListener
            session?.jumpTo(slider.value.coerceIn(0, (session?.frameCount ?: 1) - 1))
        }
        callTree.addTreeSelectionListener(jumpOnSelect(callTree) { (it as? FrameRef)?.frameId })
        branchesTree.addTreeSelectionListener(jumpOnSelect(branchesTree) { (it as? BranchHit)?.let { hit -> frameIdForBranch(hit) } })
        branchesTree.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = maybeForkPopup(e)
            override fun mouseReleased(e: MouseEvent) = maybeForkPopup(e)
        })
    }

    /** Right-click a branch → "Fork here: force <untaken edge>" → run the counterfactual. */
    private fun maybeForkPopup(e: MouseEvent) {
        if (!e.isPopupTrigger) return
        val node = branchesTree.getPathForLocation(e.x, e.y)?.lastPathComponent as? DefaultMutableTreeNode ?: return
        val hit = node.userObject as? BranchHit ?: return
        val cfgNode = session?.cfg?.nodeByBranchId(hit.branchId)
        val alternatives = cfgNode?.outgoing?.map { it.label }?.distinct()?.filter { it != hit.taken }.orEmpty()
        val menu = JPopupMenu()
        if (alternatives.isEmpty()) {
            menu.add(JMenuItem("No alternative edge to fork").apply { isEnabled = false })
        } else {
            alternatives.forEach { label ->
                menu.add(JMenuItem("Fork here: force \"$label\"").apply {
                    addActionListener { runFork(ForkOverride.BranchDecision(hit.branchId, label)) }
                })
            }
        }
        menu.addSeparator()
        menu.add(JMenuItem("Why did this go \"${hit.taken}\"?").apply {
            addActionListener {
                runInsight("Why ${hit.conditionText}") { e, s ->
                    e.answer(s.trace, "Why did \"${hit.conditionText}\" evaluate to ${hit.taken}?")
                }
            }
        })
        menu.add(JMenuItem("Propose a fix for this branch").apply {
            addActionListener { runInsight("Proposing fix") { e, s -> e.proposeFix(s.trace, hit) } }
        })
        menu.show(e.component, e.x, e.y)
    }

    private fun runFork(override: ForkOverride) {
        val f = forker
        val root = DefaultMutableTreeNode("counterfactual")
        if (f == null) {
            root.add(DefaultMutableTreeNode("No CFG loaded — cannot fork (load a trace whose CFG is in Mongo/cache)."))
        } else {
            val path = f.fork(override)
            val summaryNode = DefaultMutableTreeNode(ForkSummary(path.summary))
            path.steps.forEach { summaryNode.add(DefaultMutableTreeNode(it)) }
            root.add(summaryNode)
        }
        forkTree.model = DefaultTreeModel(root)
        expandAll(forkTree)
        tabs.selectedIndex = tabs.indexOfTab("Counterfactual").coerceAtLeast(0)
    }

    private fun jumpOnSelect(tree: JTree, frameIdOf: (Any?) -> Int?): TreeSelectionListener =
        TreeSelectionListener {
            val node = tree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return@TreeSelectionListener
            frameIdOf(node.userObject)?.let { session?.jumpToFrameId(it) }
        }

    /** Public entry point (Tools action / jetbrains:// protocol handler): load a requestId. */
    fun loadRequest(requestId: String) {
        requestIdField.text = requestId
        onLoad()
    }

    private fun onLoad() {
        val id = requestIdField.text.trim()
        if (id.isEmpty()) {
            statusLabel.text = "Enter a requestId."
            return
        }
        loadButton.isEnabled = false
        statusLabel.text = "Loading $id…"
        object : Task.Backgroundable(project, "GhostRun: loading $id", false) {
            private var result: LoadResult? = null
            private var failure: Throwable? = null
            override fun run(indicator: ProgressIndicator) {
                val loader = TraceLoader(mongoUri = PluginConfig.get("GHOSTRUN_MONGO_URI"))
                runCatching { loader.load(id) }.onSuccess { result = it }.onFailure { failure = it }
            }
            override fun onFinished() = ApplicationManager.getApplication().invokeLater {
                loadButton.isEnabled = true
                val r = result
                if (r == null) {
                    statusLabel.text = "Load failed: ${failure?.message ?: "not found"}"
                } else {
                    applyGuardAndStart(r)
                }
            }
        }.queue()
    }

    private fun applyGuardAndStart(result: LoadResult) {
        when (val guard = SourceVersionGuard.check(project.basePath, result.trace.sourceCommitSha)) {
            is SourceVersionGuard.Result.Match -> startSession(result, banner = null)
            is SourceVersionGuard.Result.NoGit ->
                startSession(result, banner = "no git repo at project root — line positions unverified")
            is SourceVersionGuard.Result.Mismatch -> {
                val choice = Messages.showDialog(
                    project,
                    "Open project HEAD (${guard.headSha.take(8)}) differs from the captured commit " +
                        "(${guard.expectedSha.take(8)}). Highlighted line positions may be inaccurate.",
                    "GhostRun — Source Mismatch",
                    arrayOf("Checkout captured commit", "Proceed anyway", "Cancel"),
                    1,
                    Messages.getWarningIcon(),
                )
                when (choice) {
                    0 -> checkoutThenStart(guard, result)
                    1 -> startSession(result, banner = "source differs from capture — line positions may be inaccurate")
                    else -> statusLabel.text = "Cancelled."
                }
            }
        }
    }

    private fun checkoutThenStart(mismatch: SourceVersionGuard.Result.Mismatch, result: LoadResult) {
        val base = project.basePath
        if (base == null) {
            startSession(result, banner = "no project path — cannot checkout")
            return
        }
        if (mismatch.workingTreeDirty) {
            val stash = Messages.showYesNoDialog(
                project,
                "Working tree has uncommitted changes. Stash them before checking out ${mismatch.expectedSha.take(8)}?",
                "GhostRun — Uncommitted Changes",
                Messages.getQuestionIcon(),
            )
            if (stash != Messages.YES) {
                startSession(result, banner = "checkout skipped (dirty tree) — proceeding on current HEAD")
                return
            }
        }
        statusLabel.text = "Checking out ${mismatch.expectedSha.take(8)}…"
        object : Task.Backgroundable(project, "GhostRun: checkout", false) {
            private var ok = false
            override fun run(indicator: ProgressIndicator) {
                val dir = java.io.File(base)
                if (mismatch.workingTreeDirty) {
                    com.headout.ghostrun.plugin.data.GitCli.stash(dir, "ghostrun-replay-${result.trace.requestId}")
                }
                ok = com.headout.ghostrun.plugin.data.GitCli.checkout(dir, mismatch.expectedSha)
            }
            override fun onFinished() = ApplicationManager.getApplication().invokeLater {
                com.intellij.openapi.vfs.VirtualFileManager.getInstance().asyncRefresh(null)
                startSession(result, banner = if (ok) null else "checkout failed — proceeding on current HEAD")
            }
        }.queue()
    }

    private fun startSession(result: LoadResult, banner: String?) {
        val s = ReplaySession(result.trace, result.cfg)
        session = s
        forker = result.cfg?.let { Forker(it, result.trace, DemoPredicateRules) }
        val llm = PluginConfig.llmOrNull()
        explainer = TraceExplainer(llm)
        insightProvider.text = if (llm != null) "LLM: ${llm.name}" else "LLM not configured — answers fall back to a factual summary"
        s.addListener { updateForFrame() }

        sliderGuard = true
        slider.minimum = 0
        slider.maximum = (s.frameCount - 1).coerceAtLeast(0)
        slider.value = 0
        sliderGuard = false

        buildCallTree(s)
        buildBranchesTree(s)
        setControlsEnabled(true)

        val outcome = when (val o = result.trace.outcome) {
            is Outcome.Success -> "SUCCESS"
            is Outcome.Error -> "ERROR(${o.message})"
        }
        val prefix = banner?.let { "⚠ $it • " } ?: ""
        statusLabel.text = "${prefix}loaded ${result.trace.requestId} • ${s.frameCount} frames • " +
            "source=${result.source} • outcome=$outcome"

        s.jumpTo(0)
        updateForFrame()
    }

    private fun updateForFrame() {
        val s = session ?: return
        val f = s.currentFrame
        frameLabel.text = "Frame ${s.currentIndex + 1}/${s.frameCount} — ${f.sourceFile}:${f.line}  ${f.methodSig}"
        backButton.isEnabled = !s.isAtStart
        forwardButton.isEnabled = !s.isAtEnd
        if (slider.value != s.currentIndex) {
            sliderGuard = true
            slider.value = s.currentIndex
            sliderGuard = false
        }
        buildVarsTree(s)
        highlighter.show(s)
    }

    // ---- tree builders ------------------------------------------------------

    private fun buildVarsTree(s: ReplaySession) {
        val f = s.currentFrame
        val root = DefaultMutableTreeNode(SectionRow("Frame ${s.currentIndex + 1}/${s.frameCount}  —  ${f.sourceFile}:${f.line}"))

        val locals = DefaultMutableTreeNode(SectionRow("locals (${f.locals.size})"))
        f.locals.toSortedMap().forEach { (k, v) -> locals.add(jsonNode(k, v)) }
        root.add(locals)

        s.branchForCurrentFrame()?.let { hit ->
            val b = DefaultMutableTreeNode(SectionRow("decision: ${hit.conditionText}  →  ${hit.taken}"))
            hit.drivenBy.toSortedMap().forEach { (k, v) -> b.add(jsonNode(k, v)) }
            root.add(b)
        }
        s.ioForCurrentFrame()?.let { io ->
            val ioNode = DefaultMutableTreeNode(SectionRow("I/O [${io.kind}]  ${io.label}"))
            ioNode.add(jsonNode("request", io.request))
            ioNode.add(jsonNode("response", io.response))
            root.add(ioNode)
        }
        varsTree.model = DefaultTreeModel(root)
        expandAll(varsTree)
    }

    /**
     * Recursively maps a captured [JsonValue] to tree nodes: objects/arrays become expandable
     * containers with every field/element as a child (nulls included); primitives are leaves.
     */
    private fun jsonNode(name: String, value: JsonValue): DefaultMutableTreeNode = when (value) {
        is JsonObject -> DefaultMutableTreeNode(ValueRow(name, "{${value.size}}", container = true)).also { node ->
            value.entries.sortedBy { it.key }.forEach { (k, v) -> node.add(jsonNode(k, v)) }
        }
        is JsonArray -> DefaultMutableTreeNode(ValueRow(name, "[${value.size}]", container = true)).also { node ->
            value.forEachIndexed { i, v -> node.add(jsonNode("[$i]", v)) }
        }
        is JsonNull -> DefaultMutableTreeNode(ValueRow(name, "null", container = false, isNull = true))
        is JsonPrimitive -> DefaultMutableTreeNode(
            ValueRow(name, if (value.isString) "\"${value.content}\"" else value.content, container = false),
        )
    }

    private fun buildCallTree(s: ReplaySession) {
        val root = DefaultMutableTreeNode("call tree")
        s.trace.callTree.forEach { root.add(callNode(it)) }
        callTree.model = DefaultTreeModel(root)
        expandAll(callTree)
    }

    private fun callNode(node: CallNode): DefaultMutableTreeNode {
        val n = DefaultMutableTreeNode(FrameRef(node.entryFrameId, node.methodSig))
        node.children.forEach { n.add(callNode(it)) }
        return n
    }

    private fun buildBranchesTree(s: ReplaySession) {
        val root = DefaultMutableTreeNode("branches (${s.trace.branches.size})")
        s.trace.branches.forEach { hit ->
            val bNode = DefaultMutableTreeNode(hit)
            s.edgesFor(hit).forEach { edge -> bNode.add(DefaultMutableTreeNode(edge)) }
            root.add(bNode)
        }
        branchesTree.model = DefaultTreeModel(root)
        expandAll(branchesTree)
    }

    private fun frameIdForBranch(hit: BranchHit): Int? =
        session?.trace?.frames?.firstOrNull { it.branchRef == hit.id }?.id

    /** Clicking the executing line opens an expandable popup of that frame's values (objects drill down). */
    private fun onEditorLineClicked(editor: Editor, line0: Int) {
        val s = session ?: return
        if (s.currentFrame.line - 1 == line0) showValuesPopup(editor, s)
    }

    private fun showValuesPopup(editor: Editor, s: ReplaySession) {
        val f = s.currentFrame
        val root = DefaultMutableTreeNode(SectionRow("${f.sourceFile}:${f.line}  ${f.methodSig}"))
        val locals = DefaultMutableTreeNode(SectionRow("locals (${f.locals.size})"))
        f.locals.toSortedMap().forEach { (k, v) -> locals.add(jsonNode(k, v)) }
        root.add(locals)
        s.branchForCurrentFrame()?.let { hit ->
            val driven = DefaultMutableTreeNode(SectionRow("drivenBy: ${hit.conditionText} → ${hit.taken}"))
            hit.drivenBy.toSortedMap().forEach { (k, v) -> driven.add(jsonNode(k, v)) }
            root.add(driven)
        }
        s.ioForCurrentFrame()?.let { io ->
            val ioNode = DefaultMutableTreeNode(SectionRow("I/O [${io.kind}] ${io.label}"))
            ioNode.add(jsonNode("request", io.request))
            ioNode.add(jsonNode("response", io.response))
            root.add(ioNode)
        }
        val tree = Tree(DefaultTreeModel(root)).apply { isRootVisible = true; cellRenderer = VarsCellRenderer() }
        expandAll(tree)
        val scroll = JBScrollPane(tree).apply { preferredSize = Dimension(460, 300) }
        JBPopupFactory.getInstance()
            .createComponentPopupBuilder(scroll, tree)
            .setTitle("Frame ${s.currentIndex + 1}/${s.frameCount} — values")
            .setResizable(true)
            .setMovable(true)
            .setRequestFocus(true)
            .createPopup()
            .showInBestPositionFor(editor)
    }

    private fun setControlsEnabled(enabled: Boolean) {
        backButton.isEnabled = enabled
        forwardButton.isEnabled = enabled
        stopButton.isEnabled = enabled
        slider.isEnabled = enabled
    }

    /** Exit replay: clear all editor highlighting/inlays and tear down the session. */
    private fun stopReplay() {
        highlighter.clear()
        session = null
        forker = null
        explainer = null
        setControlsEnabled(false)
        frameLabel.text = "Stopped."
        statusLabel.text = "Replay stopped — editor highlighting cleared. Load a requestId to replay again."
        varsTree.model = DefaultTreeModel(DefaultMutableTreeNode("locals"))
        callTree.model = DefaultTreeModel(DefaultMutableTreeNode("call stack"))
        branchesTree.model = DefaultTreeModel(DefaultMutableTreeNode("branches"))
        forkTree.model = DefaultTreeModel(DefaultMutableTreeNode("counterfactual"))
        insightArea.text = ""
        insightProvider.text = " "
    }

    private fun expandAll(tree: JTree) {
        var i = 0
        while (i < tree.rowCount) { tree.expandRow(i); i++ }
    }

    /** userObject for call-tree nodes: carries the frame to jump to. */
    private data class FrameRef(val frameId: Int, val methodSig: String) {
        override fun toString() = "$methodSig  @frame $frameId"
    }

    /** Counterfactual summary row. */
    private data class ForkSummary(val text: String)

    /** Colors fork steps: CHANGED green, UNKNOWN grey-italic, UNCHANGED dim. */
    private class ForkCellRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree, value: Any?, selected: Boolean, expanded: Boolean,
            leaf: Boolean, row: Int, hasFocus: Boolean,
        ) {
            when (val userObject = (value as? DefaultMutableTreeNode)?.userObject) {
                is ForkSummary -> append(userObject.text, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                is ForkStep -> {
                    append("${userObject.hit.sourceFile}:${userObject.hit.line}  ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    append("${userObject.hit.conditionText}  ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    when (userObject.status) {
                        ForkStatus.CHANGED -> append(
                            "${userObject.original} ⇒ ${userObject.forked}  [CHANGED]",
                            SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, GREEN),
                        )
                        ForkStatus.UNCHANGED -> append(
                            "${userObject.original} (unchanged)", SimpleTextAttributes.GRAYED_ATTRIBUTES,
                        )
                        ForkStatus.UNKNOWN -> append(
                            "${userObject.original} ⇒ ?  (undetermined — no rule for the changed input)",
                            SimpleTextAttributes(SimpleTextAttributes.STYLE_ITALIC, JBColor.GRAY),
                        )
                    }
                }
                else -> append(userObject?.toString() ?: "")
            }
        }

        companion object {
            private val GREEN = JBColor(java.awt.Color(0x2E7D32), java.awt.Color(0x7BC67E))
        }
    }

    /** Variables-tree node models. */
    private data class SectionRow(val label: String)
    private data class ValueRow(val name: String, val rendered: String, val container: Boolean, val isNull: Boolean = false)

    /** Renders variable names + values: name plain, value colored, null italic-grey, containers grey. */
    private class VarsCellRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree, value: Any?, selected: Boolean, expanded: Boolean,
            leaf: Boolean, row: Int, hasFocus: Boolean,
        ) {
            when (val userObject = (value as? DefaultMutableTreeNode)?.userObject) {
                is SectionRow -> append(userObject.label, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                is ValueRow -> {
                    append(userObject.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    if (userObject.container) {
                        append("  ${userObject.rendered}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    } else {
                        append(" = ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                        val attrs = if (userObject.isNull) {
                            SimpleTextAttributes(SimpleTextAttributes.STYLE_ITALIC, JBColor.GRAY)
                        } else {
                            SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, VALUE)
                        }
                        append(userObject.rendered, attrs)
                    }
                }
                else -> append(userObject?.toString() ?: "")
            }
        }

        companion object {
            private val VALUE = JBColor(java.awt.Color(0x1750EB), java.awt.Color(0x589DF6))
        }
    }

    /** Colors branch tree nodes: green for taken edges, grey for untaken. */
    private class BranchCellRenderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(
            tree: JTree, value: Any?, selected: Boolean, expanded: Boolean,
            leaf: Boolean, row: Int, hasFocus: Boolean,
        ) {
            val userObject = (value as? DefaultMutableTreeNode)?.userObject
            when (userObject) {
                is BranchHit -> {
                    append("${userObject.sourceFile}:${userObject.line}  ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    append(userObject.conditionText, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    append("  →  ${userObject.taken}", SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                }
                is BranchEdgeView -> {
                    val attrs = if (userObject.taken) {
                        SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, GREEN)
                    } else {
                        SimpleTextAttributes.GRAYED_ATTRIBUTES
                    }
                    val mark = if (userObject.taken) "✓ taken" else "untaken"
                    append("${userObject.label} → ${userObject.toNodeId}   [$mark]", attrs)
                }
                else -> append(userObject?.toString() ?: "")
            }
        }

        companion object {
            private val GREEN = com.intellij.ui.JBColor(java.awt.Color(0x2E7D32), java.awt.Color(0x7BC67E))
        }
    }
}
