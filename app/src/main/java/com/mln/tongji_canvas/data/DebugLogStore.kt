package com.mln.tongji_canvas.data

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.mln.tongji_canvas.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class DebugLogStore(context: Context) {
    private val dir = File(context.applicationContext.filesDir, "debug_logs")

    suspend fun save(runId: String, content: String): File = withContext(Dispatchers.IO) {
        if (!dir.exists()) dir.mkdirs()
        val safeId = runId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val file = File(dir, "$safeId.txt")
        file.writeText(content, Charsets.UTF_8)
        pruneOldLogs()
        file
    }

    suspend fun read(runId: String): String? = withContext(Dispatchers.IO) {
        getFile(runId)?.takeIf { it.exists() }?.readText(Charsets.UTF_8)
    }

    fun getFile(runId: String): File? {
        val safeId = runId.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val file = File(dir, "$safeId.txt")
        return file.takeIf { it.exists() }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        if (dir.exists()) {
            dir.listFiles()?.forEach { it.delete() }
        }
    }

    private fun pruneOldLogs(maxFiles: Int = 30) {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        if (files.size > maxFiles) {
            files.drop(maxFiles).forEach { it.delete() }
        }
    }

    companion object {
        fun shareReport(context: Context, runId: String): Boolean {
            val file = DebugLogStore(context).getFile(runId) ?: return false
            val uri = FileProvider.getUriForFile(
                context,
                "${BuildConfig.APPLICATION_ID}.fileprovider",
                file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "BatchTJ Sign-in Debug Log ($runId)")
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, "分享诊断日志")
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            return true
        }
    }
}
