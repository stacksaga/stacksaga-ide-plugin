package org.stacksaga.ide.flow.ui

import com.intellij.ide.FileIconProvider
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import org.stacksaga.ide.icons.StackSagaIcons
import javax.swing.Icon

class StackSagaFlowVirtualFile(
    val domainEntityName: String,
    val domainEntityQName: String
) : LightVirtualFile("$domainEntityName — Saga Flow", PlainTextFileType.INSTANCE, "") {

    init {
        isWritable = false
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StackSagaFlowVirtualFile) return false
        return domainEntityQName == other.domainEntityQName
    }

    override fun hashCode(): Int = domainEntityQName.hashCode()
}

class StackSagaFlowTabIconProvider : FileIconProvider, DumbAware {
    override fun getIcon(file: VirtualFile, flags: Int, project: Project?): Icon? {
        return if (file is StackSagaFlowVirtualFile) StackSagaIcons.FlowDiagram else null
    }
}
