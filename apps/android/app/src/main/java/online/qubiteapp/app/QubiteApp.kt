package online.qubiteapp.app

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import online.qubiteapp.app.ink.view.Faces
import online.qubiteapp.app.ink.view.Mates

class QubiteApp : Application() {
    /** Работа, которая должна закончиться, даже если экран закрыли: сохранение и отправка рисунков. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        Mates.face = resources.getFont(R.font.fira_code); Faces.start(this)
    }
}
