package org.stacksaga.ide.service

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiTreeChangeAdapter
import com.intellij.psi.PsiTreeChangeEvent
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import org.stacksaga.ide.model.DomainEntityModel
import org.stacksaga.ide.psi.StackSagaPsiScanner
import java.util.concurrent.CopyOnWriteArrayList

@Service(Service.Level.PROJECT)
class StackSagaProjectService(private val project: Project) : Disposable {

    private val listeners = CopyOnWriteArrayList<(List<DomainEntityModel>) -> Unit>()
    private val refreshAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)

    @Volatile
    var cachedModels: List<DomainEntityModel> = emptyList()
        private set

    init {
        PsiManager.getInstance(project).addPsiTreeChangeListener(object : PsiTreeChangeAdapter() {
            override fun childAdded(event: PsiTreeChangeEvent) = scheduleIfJava(event)
            override fun childRemoved(event: PsiTreeChangeEvent) = scheduleIfJava(event)
            override fun childReplaced(event: PsiTreeChangeEvent) = scheduleIfJava(event)
            override fun childMoved(event: PsiTreeChangeEvent) = scheduleIfJava(event)
            override fun childrenChanged(event: PsiTreeChangeEvent) = scheduleIfJava(event)
            override fun propertyChanged(event: PsiTreeChangeEvent) = scheduleIfJava(event)
        }, this)
    }

    private fun scheduleIfJava(event: PsiTreeChangeEvent) {
        val file = event.file
        if (file == null || file is PsiJavaFile) {
            scheduleRefresh()
        }
    }

    fun addListener(listener: (List<DomainEntityModel>) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (List<DomainEntityModel>) -> Unit) {
        listeners.remove(listener)
    }

    fun scheduleRefresh(delayMs: Int = 600) {
        if (project.isDisposed) return
        refreshAlarm.cancelAllRequests()
        refreshAlarm.addRequest({ refreshNow() }, delayMs)
    }

    fun refreshNow() {
        if (project.isDisposed) return
        ReadAction.nonBlocking<List<DomainEntityModel>> {
            StackSagaPsiScanner(project).scan()
        }
            .inSmartMode(project)
            .coalesceBy(this)
            .finishOnUiThread(ModalityState.defaultModalityState()) { models ->
                cachedModels = models
                listeners.forEach { it(models) }
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    override fun dispose() {
        listeners.clear()
    }

    companion object {
        fun getInstance(project: Project): StackSagaProjectService =
            project.getService(StackSagaProjectService::class.java)
    }
}
