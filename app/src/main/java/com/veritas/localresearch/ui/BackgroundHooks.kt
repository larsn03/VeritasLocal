package com.veritas.localresearch.ui

/**
 * Meldet Beginn, Fortschritt und Ende eines Laufs an die Plattform. Android haelt damit einen Vordergrunddienst
 * mit Benachrichtigung, damit der Lauf weitergeht, wenn die App im Hintergrund liegt oder geschlossen wird.
 * Auf dem Desktop bleibt [hooks] leer.
 */
object BackgroundWork {
    interface Hooks {
        /** Liefert die Nummer dieses Laufs; [finished] mit dieser Nummer beendet nur ihn, keinen spaeter gestarteten. */
        fun started(title: String): Int
        fun progress(title: String, detail: String)
        fun finished(title: String, text: String, run: Int)
    }

    @Volatile var hooks: Hooks? = null
}
