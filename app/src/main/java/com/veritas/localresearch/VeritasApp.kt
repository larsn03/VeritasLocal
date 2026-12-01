package com.veritas.localresearch

import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import com.veritas.localresearch.ui.BackgroundWork
import com.veritas.localresearch.ui.ResearchViewModel
import java.util.concurrent.atomic.AtomicInteger

/**
 * Das ViewModel gehoert dem Prozess statt der Activity: wird die App geschlossen, laeuft die Recherche im
 * Vordergrunddienst weiter, und beim erneuten Oeffnen erscheint derselbe Stand.
 */
class VeritasApp : Application(), ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()

    val researchViewModel: ResearchViewModel by lazy {
        ViewModelProvider(this, ViewModelProvider.AndroidViewModelFactory.getInstance(this))[ResearchViewModel::class.java]
    }

    override fun onCreate() {
        super.onCreate()
        com.veritas.localresearch.docs.Ocr.engine = com.veritas.localresearch.docs.AndroidOcr(this)
        BackgroundWork.hooks = object : BackgroundWork.Hooks {
            override fun started(title: String): Int {
                val gen = generation.incrementAndGet()
                send(ResearchService.ACTION_START, gen, title, "")
                return gen
            }
            override fun progress(title: String, detail: String) =
                send(ResearchService.ACTION_PROGRESS, generation.get(), title, detail)
            override fun finished(title: String, text: String, run: Int) {
                // Ein abgebrochener frueherer Lauf darf den Dienst eines neueren nicht beenden
                if (run != generation.get()) return
                val gen = run
                finishedGeneration.accumulateAndGet(gen, ::maxOf)
                send(ResearchService.ACTION_FINISH, gen, title, text)
            }
        }
    }

    /**
     * Nummer des juengsten Laufs und des zuletzt beendeten Laufs. Verhindert, dass ein verspaetetes ACTION_START
     * nach einem bereits beendeten Lauf den Foreground-Service samt 3-Stunden-WakeLock dauerhaft offen laesst.
     */
    val generation = AtomicInteger(0)
    val finishedGeneration = AtomicInteger(0)

    private fun send(action: String, gen: Int, title: String, text: String) {
        val i = Intent(this, ResearchService::class.java)
            .setAction(action)
            .putExtra(ResearchService.EXTRA_GEN, gen)
            .putExtra(ResearchService.EXTRA_TITLE, title)
            .putExtra(ResearchService.EXTRA_TEXT, text)
        runCatching {
            if (action == ResearchService.ACTION_START) ContextCompat.startForegroundService(this, i)
            else if (ResearchService.running) startService(i)
            else if (action == ResearchService.ACTION_FINISH) ResearchService.notifyDone(this, title, text)
        }.onFailure { android.util.Log.w("VeritasService", "Dienst: ${it.message}") }
    }
}
