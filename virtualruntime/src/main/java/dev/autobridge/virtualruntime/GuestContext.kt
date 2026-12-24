package dev.autobridge.virtualruntime

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * The guest's view of the app: its own class loader (custom views in layouts) and its own data per
 * slot. This separates data, it does not protect it: both slots run as this app's uid, so a guest
 * that builds paths by hand can reach the host's files. That is why only trusted APKs run.
 */
internal class GuestContext(
    base: Context,
    private val slot: Int,
    private val guestPackage: String,
    private val guestLoader: ClassLoader,
    private val appContext: Context? = null,
) : ContextWrapper(base) {
    private val root = File(base.dataDir, "vr/$slot/$guestPackage")

    private fun dir(name: String) = File(root, name).apply { mkdirs() }

    override fun getClassLoader(): ClassLoader = guestLoader
    override fun getApplicationContext(): Context = appContext ?: this
    override fun getDataDir(): File = root.apply { mkdirs() }
    override fun getFilesDir(): File = dir("files")
    override fun getNoBackupFilesDir(): File = dir("no_backup")
    override fun getCacheDir(): File = dir("cache")
    override fun getCodeCacheDir(): File = dir("code_cache")
    override fun getDir(name: String, mode: Int): File = dir("app_$name")
    override fun getFileStreamPath(name: String): File = File(filesDir, name)
    override fun openFileInput(name: String): FileInputStream = FileInputStream(getFileStreamPath(name))
    override fun openFileOutput(name: String, mode: Int): FileOutputStream =
        FileOutputStream(getFileStreamPath(name), mode and Context.MODE_APPEND != 0)
    override fun deleteFile(name: String): Boolean = getFileStreamPath(name).delete()
    override fun fileList(): Array<String> = filesDir.list()?.map { it }.orEmpty().toTypedArray()
    override fun getDatabasePath(name: String): File = File(dir("databases"), name)
    override fun openOrCreateDatabase(
        name: String,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?,
    ): SQLiteDatabase = super.openOrCreateDatabase(getDatabasePath(name).path, mode, factory)
    override fun openOrCreateDatabase(
        name: String,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?,
        errorHandler: DatabaseErrorHandler?,
    ): SQLiteDatabase = super.openOrCreateDatabase(getDatabasePath(name).path, mode, factory, errorHandler)
    override fun deleteDatabase(name: String): Boolean = SQLiteDatabase.deleteDatabase(getDatabasePath(name))
    override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
        super.getSharedPreferences("vr$slot.$guestPackage.$name", mode)
    override fun deleteSharedPreferences(name: String): Boolean =
        super.deleteSharedPreferences("vr$slot.$guestPackage.$name")
}
