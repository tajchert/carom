package com.mtajchert.carom.app.feature.notifications.impl.apps

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

@RunWith(AndroidJUnit4::class)
class AppIconsTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val pm = context.packageManager

    @After
    fun tearDown() = AppIcons.clear()

    private fun install(pkg: String) {
        shadowOf(pm).installPackage(
            PackageInfo().apply {
                packageName = pkg
                applicationInfo = ApplicationInfo().apply { packageName = pkg }
            },
        )
        // A launcher icon far larger than the row shows it.
        shadowOf(pm).setApplicationIcon(pkg, BitmapDrawable(context.resources, Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)))
    }

    @Test
    fun `decodes the icon at the displayed size on the given dispatcher and caches it`() = runTest {
        install("org.signal")
        assertNull(AppIcons.cached("org.signal", 120))
        val icon = AppIcons.load(pm, "org.signal", 120, StandardTestDispatcher(testScheduler))!!
        assertEquals(120, icon.width)
        assertEquals(120, icon.height)
        assertSame(icon, AppIcons.cached("org.signal", 120))
        assertSame(icon, AppIcons.load(pm, "org.signal", 120, StandardTestDispatcher(testScheduler)))
    }

    @Test
    fun `an app that is not installed has no icon`() = runTest {
        assertNull(AppIcons.load(pm, "com.gone", 120, StandardTestDispatcher(testScheduler)))
        assertNull(AppIcons.cached("com.gone", 120))
    }
}
