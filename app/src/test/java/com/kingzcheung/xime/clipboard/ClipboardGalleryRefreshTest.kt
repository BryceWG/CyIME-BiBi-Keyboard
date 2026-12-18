package com.kingzcheung.xime.clipboard

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(AndroidJUnit4::class)
@Config(sdk = [29], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ClipboardGalleryRefreshTest {
    @Test fun hiddenKeyboardAndExpiredHintDoNotQueryTheGallery() = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.READ_EXTERNAL_STORAGE)
        var queries = 0
        val start = 1_000_000L
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               selectionArgs: Array<out String>?, sortOrder: String?) =
                MatrixCursor(projection!!).apply {
                    queries++
                    addRow(arrayOf<Any>(1, "image/png", start / 1000, "Screenshot.png", "Screenshots", 40, "Pictures/Screenshots/"))
                }
            override fun getType(uri: Uri) = "image/png"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        }
        provider.attachInfo(app, null)
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
        val images = ClipboardImages(app, backgroundScope) { start + testScheduler.currentTime }
        runCurrent()
        assertEquals(0, queries)
        images.setKeyboardVisible(true)
        images.setKeyboardVisible(false)
        runCurrent()
        assertEquals(0, queries)
        images.setKeyboardVisible(true)
        runCurrent()
        assertNotNull(images.preview.value)
        assertEquals(1, queries)
        images.setKeyboardVisible(false)
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertNull(images.preview.value)
        assertEquals(1, queries)
        images.refresh()
        runCurrent()
        assertEquals(2, queries)
        images.setKeyboardVisible(true)
        runCurrent()
        assertEquals(3, queries)
    }
}
