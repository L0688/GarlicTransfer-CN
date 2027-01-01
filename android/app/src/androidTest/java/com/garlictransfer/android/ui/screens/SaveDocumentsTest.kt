package com.garlictransfer.android.ui.screens

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.content.res.Configuration
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.garlictransfer.android.R
import com.garlictransfer.core.localsaves.SaveFormat
import com.garlictransfer.core.localsaves.SaveInbox
import java.io.File
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SaveDocumentsTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun localizedSlotAndReviewLabels() {
        fun strings(locale: Locale) = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(locale)
        })
        val en = strings(Locale.US)
        val zh = strings(Locale.SIMPLIFIED_CHINESE)
        assertEquals("Manual save 0003", en.getString(R.string.library_manual, "0003"))
        assertEquals("手动存档 0003", zh.getString(R.string.library_manual, "0003"))
        assertTrue(zh.getString(R.string.library_change_count, 1, 17).contains("保留 17"))
        assertTrue(en.getString(R.string.library_change_count, 1, 17).contains("Keep 17"))
    }

    /** Simulate URIs returned by the system picker with no external storage permissions. */
    @Test @SdkSuppress(minSdkVersion = 29)
    fun pickedFilesAndTreesKeepTheirNamesAndBytes() {
        val testAuthority = "com.garlictransfer.test.library"
        val data = ByteArray(4096).apply { "pfsSKKey".toByteArray().copyInto(this, 0x800) }
        val source = File.createTempFile("image-", ".bin", context.cacheDir).apply { writeBytes(data) }
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
                val children = uri.lastPathSegment == "children"
                val folder = !children && uri.lastPathSegment == "root"
                val names = requireNotNull(projection)
                return MatrixCursor(names).apply {
                    val row = newRow()
                    names.forEach { column ->
                        row.add(when (column) {
                            Document.COLUMN_DOCUMENT_ID -> "image"
                            Document.COLUMN_DISPLAY_NAME -> if (folder) "PPSA01547" else "sdimg_SAVEDATASARC0003"
                            else -> "application/octet-stream"
                        })
                    }
                }
            }
            override fun openFile(uri: Uri, mode: String) =
                ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, where: String?, args: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = 0
        }
        provider.attachInfo(context, ProviderInfo().apply { this.authority = testAuthority })
        val test = object : ContextWrapper(context) {
            override fun getContentResolver(): ContentResolver = ContentResolver.wrap(provider)
        }
        try {
            val picker = SaveDocuments(test) {}
            for (tree in listOf(false, true)) SaveInbox(context.cacheDir).use { inbox ->
                if (tree) picker.folder(inbox, DocumentsContract.buildTreeDocumentUri(testAuthority, "root"))
                else picker.documents(inbox, listOf(DocumentsContract.buildDocumentUri(testAuthority, "image")))
                val save = inbox.inspect().single()
                assertEquals("sdimg_SAVEDATASARC0003", save.filename)
                assertEquals(if (tree) "PPSA01547" else null, save.title)
                assertEquals(SaveFormat.ENCRYPTED, save.format)
                assertArrayEquals(data, save.source.readBytes())
            }
        } finally {
            source.delete()
        }
    }
}
