package org.stacksaga.ide.flow.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx
import com.intellij.openapi.fileEditor.ex.FileEditorOpenMode
import com.intellij.openapi.fileEditor.ex.FileEditorOpenRequest
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.WindowManager
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.JBColor
import com.intellij.ui.jcef.JBCefApp
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.stacksaga.ide.flow.StackSagaFlowGraphBuilder
import org.stacksaga.ide.flow.StackSagaFlowJson
import org.stacksaga.ide.ui.installHandCursorOnToolbarButtons
import java.awt.BorderLayout
import java.awt.Container
import java.awt.Cursor
import java.awt.Frame
import java.beans.PropertyChangeListener
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

class StackSagaFlowFileEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile): Boolean = file is StackSagaFlowVirtualFile

    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        StackSagaFlowFileEditor(project, file as StackSagaFlowVirtualFile)

    override fun getEditorTypeId(): String = "stacksaga-flow-diagram-editor"

    override fun getPolicy(): FileEditorPolicy = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

class StackSagaFlowFileEditor(
    private val project: Project,
    private val virtualFile: StackSagaFlowVirtualFile
) : UserDataHolderBase(), FileEditor {

    private val rootPanel = JPanel(BorderLayout())
    private val statusLabel = JLabel("Loading diagram...")
    private var browser: JBCefBrowser? = null
    private var httpServer: HttpServer? = null

    init {
        rootPanel.add(createHeaderToolbar(), BorderLayout.NORTH)

        if (JBCefApp.isSupported()) {
            val server = startLocalServer()
            httpServer = server

            val cefBrowser = JBCefBrowser.createBuilder()
                .setWindowlessFramerate(60)
                .build()
            browser = cefBrowser
            Disposer.register(this, cefBrowser)

            ApplicationManager.getApplication().messageBus.connect(this).subscribe(
                LafManagerListener.TOPIC,
                LafManagerListener { pushGraphUpdate() }
            )

            cefBrowser.loadURL("http://127.0.0.1:${server.address.port}/flow-diagram.html")
            rootPanel.add(cefBrowser.component, BorderLayout.CENTER)
        } else {
            statusLabel.text = "JCEF unsupported"
            rootPanel.add(
                JLabel("JCEF is not supported in this IDE runtime; cannot render interactive diagram.", SwingConstants.CENTER),
                BorderLayout.CENTER
            )
        }
    }

    private fun createHeaderToolbar(): JComponent {
        val header = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 0, 0, 1, 0),
                JBUI.Borders.empty(2, 10)
            )
        }

        statusLabel.foreground = JBColor.GRAY
        header.add(statusLabel, BorderLayout.WEST)

        val group = DefaultActionGroup().apply {
            add(object : AnAction("Refresh Diagram", "Rescan Java code and update the flow diagram", AllIcons.Actions.Refresh), DumbAware {
                override fun actionPerformed(e: AnActionEvent) {
                    statusLabel.text = "Refreshing..."
                    pushGraphUpdate()
                }
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("StackSagaFlowEditorToolbar", group, true).apply {
            targetComponent = rootPanel
            installHandCursorOnToolbarButtons(component)
        }
        header.add(toolbar.component, BorderLayout.EAST)
        return header
    }

    private fun startLocalServer(): HttpServer {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = AppExecutorUtil.getAppExecutorService()

        server.createContext("/flow-diagram.html") { exchange ->
            val html = javaClass.getResourceAsStream("/flow-ui/flow-diagram.html")
                ?.readAllBytes()
                ?: "<html><body><h3>Unable to load flow-diagram.html</h3></body></html>".toByteArray(StandardCharsets.UTF_8)
            sendResponse(exchange, 200, "text/html; charset=UTF-8", html)
        }

        server.createContext("/api/graph") { exchange ->
            val payload = computeGraphPayloadJson()
            updateTimestamp()
            sendResponse(exchange, 200, "application/json; charset=UTF-8", payload.toByteArray(StandardCharsets.UTF_8))
        }

        server.createContext("/api/navigate") { exchange ->
            val body = exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            sendResponse(exchange, 204, "text/plain", ByteArray(0))
            handleNavigate(body)
        }

        server.createContext("/api/save-svg") { exchange ->
            val body = exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            sendResponse(exchange, 204, "text/plain", ByteArray(0))
            handleSaveExportFile(body, "stacksaga-flow.svg", "Save Saga Flow Diagram as SVG", "Choose destination SVG file", "svg")
        }

        server.createContext("/api/save-html") { exchange ->
            val body = exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8)
            sendResponse(exchange, 204, "text/plain", ByteArray(0))
            handleSaveExportFile(body, "stacksaga-flow.html", "Save Interactive Saga Flow as HTML", "Choose destination HTML file", "html")
        }

        server.createContext("/api/cursor") { exchange ->
            val mode = exchange.requestBody.readAllBytes().toString(StandardCharsets.UTF_8).trim()
            sendResponse(exchange, 204, "text/plain", ByteArray(0))
            handleCursorChange(mode)
        }

        server.start()
        return server
    }

    private fun sendResponse(exchange: HttpExchange, status: Int, contentType: String, bytes: ByteArray) {
        exchange.responseHeaders.set("Content-Type", contentType)
        exchange.responseHeaders.set("Cache-Control", "no-store")
        if (bytes.isEmpty()) {
            exchange.sendResponseHeaders(status, -1)
        } else {
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        exchange.close()
    }

    private fun commitDocumentsOnEdt() {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            if (!project.isDisposed) {
                PsiDocumentManager.getInstance(project).commitAllDocuments()
            }
        } else {
            app.invokeAndWait({
                if (!project.isDisposed) {
                    PsiDocumentManager.getInstance(project).commitAllDocuments()
                }
            }, ModalityState.any())
        }
    }

    private fun computeGraphPayloadJson(): String {
        if (project.isDisposed) return """{"isLightTheme":false,"graph":null}"""
        commitDocumentsOnEdt()
        DumbService.getInstance(project).waitForSmartMode()

        val graphJson = ReadAction.compute<String?, Throwable> {
            val domainClass = JavaPsiFacade.getInstance(project)
                .findClass(virtualFile.domainEntityQName, GlobalSearchScope.projectScope(project))
                ?: return@compute null
            val graph = StackSagaFlowGraphBuilder(project).buildForDomainEntity(domainClass)
            StackSagaFlowJson.toJson(graph)
        }
        val isLight = JBColor.isBright()
        return if (graphJson != null) {
            """{"isLightTheme":$isLight,"graph":$graphJson}"""
        } else {
            """{"isLightTheme":$isLight,"graph":null}"""
        }
    }

    private fun pushGraphUpdate() {
        val cefBrowser = browser ?: return
        if (project.isDisposed) return
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            PsiDocumentManager.getInstance(project).commitAllDocuments()
            ReadAction.nonBlocking<String> {
                val graphJson = JavaPsiFacade.getInstance(project)
                    .findClass(virtualFile.domainEntityQName, GlobalSearchScope.projectScope(project))
                    ?.let { StackSagaFlowGraphBuilder(project).buildForDomainEntity(it) }
                    ?.let { StackSagaFlowJson.toJson(it) }
                val isLight = JBColor.isBright()
                if (graphJson != null) {
                    """{"isLightTheme":$isLight,"graph":$graphJson}"""
                } else {
                    """{"isLightTheme":$isLight,"graph":null}"""
                }
            }
                .inSmartMode(project)
                .coalesceBy(this)
                .finishOnUiThread(ModalityState.defaultModalityState()) { payload ->
                    if (!project.isDisposed) {
                        cefBrowser.cefBrowser.executeJavaScript(
                            "if (window.renderStackSagaFlow) { window.renderStackSagaFlow($payload); }",
                            cefBrowser.cefBrowser.url,
                            0
                        )
                        updateTimestamp()
                    }
                }
                .submit(AppExecutorUtil.getAppExecutorService())
        }
    }

    private fun updateTimestamp() {
        val time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        ApplicationManager.getApplication().invokeLater {
            if (!project.isDisposed) {
                statusLabel.text = "${virtualFile.domainEntityName} — Updated at $time"
            }
        }
    }

    private fun handleNavigate(payload: String?) {
        if (payload.isNullOrBlank()) return
        val sepIdx = payload.indexOf('\n')
        if (sepIdx <= 0) return
        val path = payload.substring(0, sepIdx).trim()
        val line = payload.substring(sepIdx + 1).trim().toIntOrNull() ?: 1

        ApplicationManager.getApplication().invokeLater({
            if (project.isDisposed) return@invokeLater
            val vFile = LocalFileSystem.getInstance().findFileByPath(path)
                ?: LocalFileSystem.getInstance().refreshAndFindFileByPath(path)
                ?: return@invokeLater

            val manager = FileEditorManagerEx.getInstanceEx(project)
            val mainFrame = WindowManager.getInstance().getFrame(project)
            val mainSplitters = (mainFrame as? java.awt.Component)?.let { manager.getSplittersFor(it) }
                ?: manager.splitters
            val targetWindow = mainSplitters.currentWindow
                ?: mainSplitters.getWindows().firstOrNull { !it.isDisposed }

            if (mainFrame is Frame) {
                if ((mainFrame.extendedState and Frame.ICONIFIED) != 0) {
                    mainFrame.extendedState = mainFrame.extendedState and Frame.ICONIFIED.inv()
                }
                mainFrame.isVisible = true
                mainFrame.toFront()
                mainFrame.requestFocus()
            }

            if (targetWindow != null) {
                val composite = manager.openFile(
                    vFile,
                    FileEditorOpenRequest(
                        targetWindow = targetWindow,
                        openMode = FileEditorOpenMode.DEFAULT,
                        selectAsCurrent = true,
                        reuseOpen = true,
                        requestFocus = true
                    )
                )
                val textEditor = (composite.allEditors.firstOrNull { it is TextEditor } as? TextEditor)
                    ?: (targetWindow.findFileComposite(vFile)?.allEditors?.firstOrNull { it is TextEditor } as? TextEditor)
                    ?: (manager.getSelectedEditor(vFile) as? TextEditor)

                if (textEditor != null) {
                    val editor = textEditor.editor
                    val lineCount = editor.document.lineCount.coerceAtLeast(1)
                    val targetLine = (line - 1).coerceIn(0, lineCount - 1)
                    editor.caretModel.moveToLogicalPosition(LogicalPosition(targetLine, 0))
                    editor.scrollingModel.scrollToCaret(ScrollType.CENTER)
                    IdeFocusManager.getInstance(project).requestFocus(editor.contentComponent, true)
                } else {
                    OpenFileDescriptor(project, vFile, (line - 1).coerceAtLeast(0), 0).navigate(true)
                }
            } else {
                // Fallback if main frame currently has zero open editor splits
                val opened = OpenFileDescriptor(project, vFile, (line - 1).coerceAtLeast(0), 0)
                opened.navigate(true)
            }

            if (mainFrame is Frame) {
                ApplicationManager.getApplication().invokeLater({
                    if (!project.isDisposed) {
                        mainFrame.toFront()
                    }
                }, ModalityState.any())
            }
        }, ModalityState.any())
    }

    private fun handleSaveExportFile(
        payload: String?,
        fallbackFileName: String,
        dialogTitle: String,
        dialogDescription: String,
        extension: String
    ) {
        if (payload.isNullOrBlank()) return
        val sepIdx = payload.indexOf('\n')
        if (sepIdx <= 0) return
        val defaultName = payload.substring(0, sepIdx).trim().ifEmpty { fallbackFileName }
        val fileContent = payload.substring(sepIdx + 1)

        ApplicationManager.getApplication().invokeLater({
            if (project.isDisposed) return@invokeLater
            val descriptor = FileSaverDescriptor(dialogTitle, dialogDescription, extension)
            val wrapper = FileChooserFactory.getInstance()
                .createSaveFileDialog(descriptor, project)
                .save(project.guessProjectDir(), defaultName) ?: return@invokeLater
            try {
                wrapper.file.writeText(fileContent, StandardCharsets.UTF_8)
                LocalFileSystem.getInstance().refreshAndFindFileByIoFile(wrapper.file)
            } catch (ex: Exception) {
                Messages.showErrorDialog(project, "Failed to save ${extension.uppercase()}: ${ex.message}", "Save ${extension.uppercase()} Error")
            }
        }, ModalityState.any())
    }

    private fun handleCursorChange(mode: String) {
        val cursorType = when (mode) {
            "pointer" -> Cursor.HAND_CURSOR
            "grabbing" -> Cursor.MOVE_CURSOR
            "wait" -> Cursor.WAIT_CURSOR
            else -> Cursor.DEFAULT_CURSOR
        }
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val cursor = Cursor.getPredefinedCursor(cursorType)
            val cefBrowser = browser ?: return@invokeLater
            applyCursorRecursively(cefBrowser.component, cursor)
            cefBrowser.cefBrowser.uiComponent?.cursor = cursor
        }
    }

    private fun applyCursorRecursively(component: java.awt.Component, cursor: Cursor) {
        component.cursor = cursor
        if (component is Container) {
            for (child in component.components) {
                applyCursorRecursively(child, cursor)
            }
        }
    }

    override fun getComponent(): JComponent = rootPanel
    override fun getPreferredFocusedComponent(): JComponent? = browser?.component ?: rootPanel
    override fun getName(): String = "Saga Flow Diagram"
    override fun setState(state: com.intellij.openapi.fileEditor.FileEditorState) {}
    override fun isModified(): Boolean = false
    override fun isValid(): Boolean = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun getFile(): VirtualFile = virtualFile

    override fun dispose() {
        httpServer?.stop(0)
        httpServer = null
    }
}
