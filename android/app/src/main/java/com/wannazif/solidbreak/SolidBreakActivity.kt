package com.wannazif.solidbreak

import android.app.Activity
import android.app.NativeActivity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.FileObserver
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import android.widget.Toast
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class SolidBreakActivity : NativeActivity() {

    companion object {
        private const val REQ_OPEN = 1
        private const val REQ_SAVE = 2
        private const val REQ_FOLDER = 3
        private const val FOLDER = "folder"

        // Needed for the `external` function below; NativeActivity's own load does not bind it.
        init {
            System.loadLibrary("solidbreak_native")
        }
    }

    private external fun nativeOnPicked(path: String?)

    // A FileObserver stops when it is garbage collected, so they are held here.
    private val mirrors = ConcurrentHashMap<String, FileObserver>()
    private var saveExtensions = ""

    // Local path -> document URI, so Save still reaches the document after a restart.
    private val documents by lazy { getSharedPreferences("saf_documents", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Stage HOME and XDG_DATA_HOME before NativeActivity loads libsolidbreak_native.so
        val appFilesDir = filesDir.absolutePath
        val xdgDataHome = File(filesDir, ".local/share")
        val fontsDir = File(xdgDataHome, "fonts")
        if (!fontsDir.exists()) {
            fontsDir.mkdirs()
        }

        try {
            Os.setenv("HOME", appFilesDir, true)
            Os.setenv("XDG_DATA_HOME", xdgDataHome.absolutePath, true)
            Os.setenv("XDG_CONFIG_HOME", File(filesDir, ".config").apply { mkdirs() }.absolutePath, true)
            Os.setenv("XDG_CACHE_HOME", cacheDir.absolutePath, true)
        } catch (_: Throwable) {
            // Ignore if already set
        }

        stageBundledFonts(fontsDir)
        super.onCreate(savedInstanceState)
        saveExtensions = savedInstanceState?.getString("saveExtensions") ?: ""
        for ((path, uri) in documents.all) {
            val local = File(path)
            if (local.exists()) mirror(local, Uri.parse(uri as String))
        }
    }

    @Suppress("unused") // called from saf.rs
    fun hasSaveFolder(): Boolean = saveFolder() != null

    /** The chosen save folder, or null if none was chosen or Android no longer allows writing to it. */
    private fun saveFolder(): Uri? {
        val chosen = getSharedPreferences("saf_folder", Context.MODE_PRIVATE).getString(FOLDER, null)
        return contentResolver.persistedUriPermissions
            .firstOrNull { it.uri.toString() == chosen && it.isReadPermission && it.isWritePermission }
            ?.uri
    }

    /** Android's folder dialog is also the read and write permission request: the person taps Allow. */
    @Suppress("unused") // called from saf.rs, after its dialog
    fun chooseSaveFolder() {
        runOnUiThread {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_FOLDER)
            } catch (e: Exception) {
                toast("Could not open the folder picker: ${e.message}")
            }
        }
    }

    private fun onSaveFolderChosen(data: Intent?) {
        val tree = data?.data ?: return
        val access = data.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        runCatching { contentResolver.takePersistableUriPermission(tree, access) }
            .onSuccess {
                getSharedPreferences("saf_folder", Context.MODE_PRIVATE)
                    .edit().putString(FOLDER, tree.toString()).apply()
            }
            .onFailure { toast("Could not keep access to that folder: ${it.message}") }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("saveExtensions", saveExtensions)
    }

    @Suppress("unused") // called from saf.rs
    fun openFile() {
        runOnUiThread { pick(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"), REQ_OPEN) }
    }

    @Suppress("unused") // called from saf.rs
    fun saveFile(name: String, extensions: String) {
        saveExtensions = extensions
        runOnUiThread {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                .setType("application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, name)
            pick(intent, REQ_SAVE)
        }
    }

    private fun pick(intent: Intent, request: Int) {
        try {
            saveFolder()?.let { tree ->
                val start = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, start)
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent.addCategory(Intent.CATEGORY_OPENABLE), request)
        } catch (e: Exception) {
            toast("Could not open the file picker: ${e.message}")
            nativeOnPicked(null)
        }
    }

    @Deprecated("NativeActivity uses classic onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FOLDER) {
            if (resultCode == Activity.RESULT_OK) onSaveFolderChosen(data)
            return
        }
        if (requestCode != REQ_OPEN && requestCode != REQ_SAVE) return
        val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
        if (data == null || uri == null) {
            nativeOnPicked(null)
            return
        }
        val access = data.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        runCatching { contentResolver.takePersistableUriPermission(uri, access) }
        Thread {
            val path = try {
                localCopy(uri, requestCode == REQ_OPEN)
            } catch (e: Throwable) {
                toast("Could not use that file: ${e.message}")
                null
            }
            nativeOnPicked(path)
        }.start()
    }

    /** The local path SolidCraft reads or writes in place of [uri]. */
    private fun localCopy(uri: Uri, opening: Boolean): String {
        var name = contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?.replace('/', '_')
            ?: "design"
        // SolidCraft picks the format by extension, which the person may have typed away.
        val wanted = saveExtensions.split(',').filter { it.isNotEmpty() }
        if (!opening && wanted.isNotEmpty() && wanted.none { name.endsWith(".$it", ignoreCase = true) }) {
            name = "$name.${wanted.first()}"
        }
        val local = File(filesDir, "documents/${uri.toString().hashCode().toUInt()}/$name")
        local.parentFile!!.mkdirs()
        mirrors.remove(local.path)?.stopWatching() // copying in must not copy straight back out
        if (opening) {
            contentResolver.openInputStream(uri)!!.use { input ->
                local.outputStream().use { input.copyTo(it) }
            }
        } else {
            local.delete()
        }
        documents.edit().putString(local.path, uri.toString()).apply()
        mirror(local, uri)
        return local.path
    }

    /** Copies [local] to [uri] each time SolidCraft finishes writing it. */
    private fun mirror(local: File, uri: Uri) {
        val observer = object : FileObserver(local.parentFile!!, FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                if (path != local.name) return
                try {
                    contentResolver.openOutputStream(uri, "wt")!!.use { out ->
                        local.inputStream().use { it.copyTo(out) }
                    }
                } catch (e: Exception) {
                    toast("Could not save ${local.name}: ${e.message}")
                }
            }
        }
        observer.startWatching()
        mirrors.put(local.path, observer)?.stopWatching()
    }

    private fun toast(message: String) {
        runOnUiThread { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    }

    private fun stageBundledFonts(destDir: File) {
        try {
            val assetList = assets.list("") ?: return
            for (name in assetList) {
                if (name.endsWith(".ttf", ignoreCase = true) || name.endsWith(".otf", ignoreCase = true)) {
                    val outFile = File(destDir, name)
                    if (!outFile.exists()) {
                        assets.open(name).use { input ->
                            outFile.outputStream().use { output ->
                                input.copyTo(output)
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Optional bundled fonts in Phase 1
        }
    }
}
