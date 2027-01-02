package com.garlictransfer.android.session

import android.content.Context
import com.garlictransfer.core.localsaves.SaveImports
import java.io.File

object Profiles {
    private var work: File? = null

    /** A killed process cannot keep a picker or upload alive. Remove only its private scratch data. */
    @Synchronized
    fun scratch(context: Context): File {
        val dir = File(context.applicationContext.noBackupFilesDir, "save-staging")
        if (work == dir && dir.isDirectory) return dir
        if (dir.exists() && !dir.deleteRecursively()) throw java.io.IOException("Cannot clean temporary save files")
        if (!dir.mkdirs()) throw java.io.IOException("Cannot create a private staging directory")
        work = dir
        return dir
    }

    fun imports(context: Context) = SaveImports(File(context.applicationContext.noBackupFilesDir, "save-imports"))

    fun root(context: Context): File = File(context.applicationContext.filesDir, "profiles")

    fun dir(context: Context, hostId: String): File = File(root(context), hostId)

    /** Host IDs of profiles that hold a downloaded metadata.db. */
    fun available(context: Context): List<String> =
        root(context).listFiles()
            ?.filter { it.isDirectory && File(it, "metadata.db").isFile }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()

    fun metadata(context: Context, hostId: String): File = File(dir(context, hostId), "metadata.db")

    fun pairingPrefix(context: Context, hostId: String, systemVersion: String): File =
        File(
            context.applicationContext.filesDir,
            "pairings/${hostId.uppercase()}-${systemVersion.uppercase()}/pairing-prefix.bin",
        )
}
