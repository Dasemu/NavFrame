package dev.navframe.app

import android.content.Context
import android.util.AtomicFile
import dev.navframe.core.RiderProfile
import java.io.File

/**
 * The rider's pace profile, kept in the app's private no-backup storage: it never leaves the phone,
 * not even in a cloud backup. Call on IO.
 */
internal class RiderProfileStore(private val directory: File) {
    constructor(context: Context) : this(context.applicationContext.noBackupFilesDir)
    internal val file = File(directory, "rider-profile.json")
    private val atomic = AtomicFile(file)

    fun load(): RiderProfile = synchronized(gate) {
        try { if (file.exists() || File(file.path + ".bak").exists()) RiderProfile.fromJson(atomic.readFully().toString(Charsets.UTF_8)) else RiderProfile() }
        catch (_: Exception) { RiderProfile() }
    }

    /** [json] from [RiderProfile.toJson], taken on the thread that owns the profile. */
    fun save(json: String): Boolean = synchronized(gate) {
        try {
            val bytes = json.toByteArray(Charsets.UTF_8)
            val output = atomic.startWrite()
            try { output.write(bytes); output.fd.sync(); atomic.finishWrite(output) }
            catch (error: Exception) { atomic.failWrite(output); throw error }
            true
        } catch (_: Exception) { false }
    }

    fun clear(): Boolean = synchronized(gate) {
        try {
            atomic.delete()
            !file.exists() && !File(file.path + ".bak").exists() && !File(file.path + ".new").exists()
        } catch (_: Exception) { false }
    }

    private companion object { val gate = Any() }
}
