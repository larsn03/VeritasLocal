package androidx.activity.result.contract

import android.net.Uri
import com.veritas.localresearch.i18n.tr
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import javax.swing.JOptionPane

/** Desktop-Ersatz: Vertraege fuer Datei oeffnen und speichern, ausgefuehrt mit dem Dateidialog des Systems. */
abstract class ActivityResultContract<I, O> {
    abstract fun run(input: I): O
}

object ActivityResultContracts {
    /** Datei oeffnen; die Eingabe sind MIME-Typen (auf dem Desktop ohne Filter). */
    class OpenDocument : ActivityResultContract<Array<String>, Uri?>() {
        override fun run(input: Array<String>): Uri? {
            val d = FileDialog(null as Frame?, tr("dlg_open"), FileDialog.LOAD)
            d.isVisible = true
            val name = d.file ?: return null
            return Uri.fromFile(File(d.directory, name))
        }
    }

    /** Ordner waehlen; die Eingabe ist der Startordner (auf dem Desktop ohne Bedeutung). */
    class OpenDocumentTree : ActivityResultContract<Uri?, Uri?>() {
        override fun run(input: Uri?): Uri? {
            val c = javax.swing.JFileChooser()
            c.dialogTitle = tr("dlg_folder")
            c.fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
            c.isAcceptAllFileFilterUsed = false
            if (c.showOpenDialog(null) != javax.swing.JFileChooser.APPROVE_OPTION) return null
            return c.selectedFile?.let { Uri.fromFile(it) }
        }
    }

    /** Datei speichern; die Eingabe ist der vorgeschlagene Dateiname. */
    class CreateDocument(private val mime: String) : ActivityResultContract<String, Uri?>() {
        override fun run(input: String): Uri? {
            val d = FileDialog(null as Frame?, tr("dlg_save"), FileDialog.SAVE)
            d.file = input
            d.isVisible = true
            val name = d.file ?: return null
            val ext = input.substringAfterLast('.', "")
            val appended = ext.isNotEmpty() && !name.endsWith(".$ext", ignoreCase = true)
            val fixed = if (appended) "$name.$ext" else name
            val target = File(d.directory, fixed)
            // Wenn wir die Dateiendung erst nach dem Dialog anhaengen und die Datei schon existiert, nachfragen!
            if (appended && target.exists()) {
                val res = JOptionPane.showConfirmDialog(
                    null,
                    "${target.name} exists. Overwrite?",
                    tr("dlg_save"),
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE
                )
                if (res != JOptionPane.YES_OPTION) return null
            }
            return Uri.fromFile(target)
        }
    }
}
