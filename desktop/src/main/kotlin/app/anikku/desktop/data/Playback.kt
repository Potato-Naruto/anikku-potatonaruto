package app.anikku.desktop.data

import java.awt.Desktop
import java.nio.file.Path
import javax.swing.JFileChooser

object Playback {
    /**
     * Hands the file to the default video player of the operating system.
     * Returns false when there is no player or the file is gone.
     */
    fun open(path: Path): Boolean {
        val file = path.toFile()
        if (!file.exists()) return false

        return runCatching {
            val desktop = Desktop.getDesktop()
            if (Desktop.isDesktopSupported() && desktop.isSupported(Desktop.Action.OPEN)) {
                desktop.open(file)
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }
}

object FolderPicker {
    fun pick(): Path? {
        val chooser = JFileChooser().apply {
            dialogTitle = "Add library folder"
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            isMultiSelectionEnabled = false
        }
        return if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
            chooser.selectedFile?.toPath()
        } else {
            null
        }
    }
}
