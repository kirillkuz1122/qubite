package online.qubiteapp.app

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class QubiteApp : Application() {
    /** Работа, которая должна закончиться, даже если экран закрыли: сохранение и отправка рисунков. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
}
