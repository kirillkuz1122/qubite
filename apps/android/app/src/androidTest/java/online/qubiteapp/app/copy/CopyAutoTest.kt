package online.qubiteapp.app.copy

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import online.qubiteapp.app.QubiteApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Автокопия фото и видео включается только явно, а сайт видит её состояние без перезапуска. */
@RunWith(AndroidJUnit4::class)
class CopyAutoTest {
    private val app = ApplicationProvider.getApplicationContext<QubiteApp>()

    @Test fun autoSwitchIsExplicitAndToldToSite() {
        val settings = CopySettings(app); val before = settings.auto
        try {
            CopyJobs.setAuto(app, false)
            val off = Copier.brief(app)
            assertFalse(off.getBoolean("auto"))
            assertEquals(Phone.allowed(app), off.getBoolean("allowed"))
            assertTrue(off.has("mobile")); assertTrue(off.has("last")); assertFalse(off.getBoolean("going"))
            CopyJobs.setAuto(app, true)
            assertTrue(settings.auto)
            assertTrue(Copier.brief(app).getBoolean("auto"))
            CopyJobs.disableAuto(app)
            assertFalse(settings.auto)
            assertFalse(Copier.brief(app).getBoolean("auto"))
        } finally {
            settings.auto = before
            CopyJobs.watch(app)
        }
    }
}
