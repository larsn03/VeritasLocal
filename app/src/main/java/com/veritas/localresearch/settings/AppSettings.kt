package com.veritas.localresearch.settings

import android.content.Context
import com.veritas.localresearch.i18n.I18n
import com.veritas.localresearch.i18n.tr
import com.veritas.localresearch.scraping.SearchEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Laenge und Ausfuehrlichkeit der Antwort. [tokenFactor] skaliert das Schreibbudget, [extraFacts] die Zahl der
 * gesuchten Fakten, [sentences] die Satzzahl je Abschnitt; [outline] = Gliederung in Abschnitte.
 */
enum class AnswerLength(private val key: String, val tokenFactor: Float, val extraFacts: Int, val sentences: String, val outline: Boolean) {
    SHORT("len_short", 0.45f, -2, "2 bis 4", false),
    MEDIUM("len_medium", 1.0f, 0, "3 bis 6", true),
    LONG("len_long", 1.8f, 4, "5 bis 9", true);

    val label: String get() = tr(key)
}

/** Woraus die Antwort kommt: Websuche, eigene Dokumente oder beides. */
enum class SourceMode(private val key: String) {
    WEB("src_web"), DOCS("src_docs"), BOTH("src_both");

    val label: String get() = tr(key)
}

data class AppSettings(
    val enabledEngines: Set<String> = SearchEngine.entries.filter { it.enabledByDefault }.map { it.id }.toSet(),
    val searxngUrl: String = "",
    val useWikipedia: Boolean = true,
    val useArxiv: Boolean = true,
    /** Quellen aus den Einzelnachweisen der gelesenen Wikipedia-Artikel mitlesen. */
    val useWikiRefs: Boolean = true,
    /** Wissenschaftliche Arbeiten aus OpenAlex, Semantic Scholar und Crossref, mit zitierten und zitierenden Arbeiten. */
    val useScholar: Boolean = true,
    /** Eigener OpenAlex-Schluessel (frei); bleibt auf dem Geraet und geht nur an api.openalex.org. */
    val openAlexKey: String = "",
    val embeddingPresetId: String = "e5-small-onnx",
    val defaultDepth: Int = 2,
    val showTimings: Boolean = true,
    /** Plan (Kapitel oder Suchanfragen) vor der Recherche zeigen und bestaetigen lassen; sonst gilt er sofort. */
    val confirmPlan: Boolean = false,
    val useReranker: Boolean = true,
    val answerLength: AnswerLength = AnswerLength.MEDIUM,
    /** Selbst festgelegte Laenge der Antwort in Woertern; 0 = Stufe aus [answerLength]. */
    val answerWords: Int = 0,
    val citationStyle: com.veritas.localresearch.export.CitationStyle = com.veritas.localresearch.export.CitationStyle.APA7,
    val sourceMode: SourceMode = SourceMode.WEB,
    /** Desktop: Modell auf der Grafikkarte rechnen lassen (Vulkan), wenn eine da ist. */
    val useGpu: Boolean = true,
    /** Sprache der Oberflaeche als Code (de, en, ...); leer = Systemsprache. */
    /** Sprache der Oberflaeche; Voreinstellung Englisch, "" folgt der Systemsprache. */
    val uiLanguage: String = "en",
    /** Sprachmodell auf einem OpenAI-kompatiblen Server statt auf dem Geraet. */
    val useEndpoint: Boolean = false,
    val endpointUrl: String = "",
    /** Schluessel fuer den Server; bleibt auf dem Geraet und geht nur an [endpointUrl]. */
    val endpointKey: String = "",
    val endpointModel: String = "",
    /**
     * Server (Schema, Host und Port), fuer den der Schluessel gilt; an einen anderen geht er nicht. Leer, solange
     * keine gueltige Adresse dastand: dann bindet [withBoundKey] ihn vor der ersten Nutzung an die aktuelle Adresse.
     */
    val endpointKeyHost: String = "",
    /** Zuletzt gewaehltes Sprachmodell (Dateiname), wird beim Start wieder geladen. */
    val lastModel: String = ""
) {
    val endpoint: com.veritas.localresearch.llm.EndpointConfig
        get() = com.veritas.localresearch.llm.EndpointConfig(endpointUrl,
            if (endpointKeyHost.isNotEmpty() && endpointKeyHost == originOf(endpointUrl)) endpointKey else "", endpointModel)

    /** Schluessel fuer die Anzeige: der gebundene, oder der noch ungebundene, den der Nutzer gerade eingibt. */
    val endpointKeyShown: String
        get() = if (endpointKeyHost.isEmpty() || endpointKeyHost == originOf(endpointUrl)) endpointKey else ""

    /** Bindet einen noch ungebundenen Schluessel an die jetzige Adresse (vor dem ersten Senden). */
    fun withBoundKey(): AppSettings {
        if (endpointKey.isEmpty() || endpointKeyHost.isNotEmpty()) return this
        return originOf(endpointUrl)?.let { copy(endpointKeyHost = it) } ?: this
    }

    companion object {
        /** Host einer Adresse in Kleinbuchstaben, null ohne gueltigen Host. */
        fun hostOf(url: String): String? = runCatching {
            java.net.URI(url.trim()).host?.lowercase()?.trim('[', ']')?.takeIf { it.isNotBlank() }
        }.getOrNull()

        /** "schema://host:port" in Kleinbuchstaben (Standardport je Schema), null ohne gueltige Adresse. */
        fun originOf(url: String): String? {
            val m = ORIGIN_REGEX.find(url.trim()) ?: return null
            val scheme = m.groupValues[1].lowercase()
            val host = m.groupValues[2].lowercase().trimEnd('.').takeIf { it.isNotEmpty() } ?: return null
            val port = m.groupValues[3].toIntOrNull() ?: if (scheme == "https") 443 else 80
            return "$scheme://$host:$port"
        }

        private val ORIGIN_REGEX = Regex("^(https?)://(?:[^@/?#]*@)?(\\[[0-9A-Fa-f:.]+]|[^:/?#\\s]+)(?::(\\d{1,5}))?(?:[/?#]|$)", RegexOption.IGNORE_CASE)
    }

    /** Server ist gewaehlt und vollstaendig eingetragen. */
    val endpointActive: Boolean get() = useEndpoint && endpoint.isComplete

    fun engines(): List<SearchEngine> = SearchEngine.entries.filter { it.id in enabledEngines }
}

class SettingsStore(context: Context) {
    val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** Eigene Datei fuer Budgets und Pausen der Suchmaschinen. */
    val enginePrefs = context.getSharedPreferences("search_engines", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(load())
    val state: StateFlow<AppSettings> = _state.asStateFlow()
    val current: AppSettings get() = _state.value

    /** Ein Testlauf hat Werte nur fuer diesen Lauf gesetzt. */
    @Volatile private var transientRun = false

    private companion object {
        /** Suchmaschinen bis 1.5.0; gespeicherte Einstellungen ohne "engines_known" kennen nur diese. */
        val LEGACY_ENGINES = setOf("ddg", "bing", "startpage", "mojeek", "marginalia", "searxng")
    }

    init {
        I18n.setPreference(_state.value.uiLanguage)
    }

    private fun load(): AppSettings {
        val d = AppSettings()
        return AppSettings(
            enabledEngines = prefs.getStringSet("engines", null)?.toSet()?.let { saved ->
                // Suchmaschinen, die nach dem letzten Speichern dazukamen, mit ihrer Voreinstellung aufnehmen
                val known = prefs.getStringSet("engines_known", null) ?: LEGACY_ENGINES
                saved + SearchEngine.entries.filter { it.enabledByDefault && it.id !in known }.map { it.id }
            } ?: d.enabledEngines,
            searxngUrl = prefs.getString("searxng", d.searxngUrl).orEmpty(),
            useWikipedia = prefs.getBoolean("wikipedia", d.useWikipedia),
            useArxiv = prefs.getBoolean("arxiv", d.useArxiv),
            useWikiRefs = prefs.getBoolean("wiki_refs", d.useWikiRefs),
            useScholar = prefs.getBoolean("scholar", d.useScholar),
            openAlexKey = prefs.getString("openalex_key", d.openAlexKey).orEmpty(),
            embeddingPresetId = prefs.getString("embedding", d.embeddingPresetId) ?: d.embeddingPresetId,
            defaultDepth = prefs.getInt("depth", d.defaultDepth).coerceIn(1, 3),
            showTimings = prefs.getBoolean("timings", d.showTimings),
            // Eigener Schluessel: der Plan wird bei allen standardmaessig automatisch freigegeben
            confirmPlan = !prefs.getBoolean("plan_auto", !d.confirmPlan),
            useReranker = prefs.getBoolean("reranker", d.useReranker),
            answerLength = AnswerLength.entries.firstOrNull { it.name == prefs.getString("length", null) } ?: d.answerLength,
            answerWords = prefs.getInt("words", d.answerWords).let { w ->
                if (w <= 0) 0 else w.coerceIn(com.veritas.localresearch.pipeline.LengthSpec.MIN_WORDS, com.veritas.localresearch.pipeline.LengthSpec.MAX_WORDS)
            },
            citationStyle = com.veritas.localresearch.export.CitationStyle.entries.firstOrNull { it.name == prefs.getString("citation", null) } ?: d.citationStyle,
            sourceMode = SourceMode.entries.firstOrNull { it.name == prefs.getString("sources", null) } ?: d.sourceMode,
            useGpu = prefs.getBoolean("gpu", d.useGpu),
            uiLanguage = prefs.getString("ui_lang", d.uiLanguage).orEmpty(),
            useEndpoint = prefs.getBoolean("endpoint_on", d.useEndpoint),
            endpointUrl = prefs.getString("endpoint_url", d.endpointUrl).orEmpty(),
            endpointKey = prefs.getString("endpoint_key", d.endpointKey).orEmpty(),
            endpointModel = prefs.getString("endpoint_model", d.endpointModel).orEmpty(),
            endpointKeyHost = prefs.getString("endpoint_key_host", d.endpointKeyHost).orEmpty(),
            lastModel = prefs.getString("last_model", d.lastModel).orEmpty()
        )
    }

    /** [persist] false: nur fuer diesen Lauf (Testlaeufe ueber Startparameter), die gespeicherten Einstellungen bleiben. */
    @Synchronized
    fun update(persist: Boolean = true, transform: (AppSettings) -> AppSettings) {
        val next = transform(_state.value)
        _state.value = next
        I18n.setPreference(next.uiLanguage)
        if (!persist) { transientRun = true; return }
        // Nach einem Testlauf nur die Aenderung speichern, nicht dessen Werte
        val base = if (transientRun) load() else next
        val toSave = if (transientRun) transform(base) else next
        prefs.edit()
            .putStringSet("engines", toSave.enabledEngines)
            .putStringSet("engines_known", SearchEngine.entries.map { it.id }.toSet())
            .putString("searxng", toSave.searxngUrl)
            .putBoolean("wikipedia", toSave.useWikipedia)
            .putBoolean("arxiv", toSave.useArxiv)
            .putBoolean("wiki_refs", toSave.useWikiRefs)
            .putBoolean("scholar", toSave.useScholar)
            .putString("openalex_key", toSave.openAlexKey)
            .putString("embedding", toSave.embeddingPresetId)
            .putInt("depth", toSave.defaultDepth)
            .putBoolean("timings", toSave.showTimings)
            .putBoolean("plan_auto", !toSave.confirmPlan)
            .putBoolean("reranker", toSave.useReranker)
            .putString("length", toSave.answerLength.name)
            .putInt("words", toSave.answerWords)
            .putString("citation", toSave.citationStyle.name)
            .putString("sources", toSave.sourceMode.name)
            .putBoolean("gpu", toSave.useGpu)
            .putString("ui_lang", toSave.uiLanguage)
            .putBoolean("endpoint_on", toSave.useEndpoint)
            .putString("endpoint_url", toSave.endpointUrl)
            .putString("endpoint_key", toSave.endpointKey)
            .putString("endpoint_model", toSave.endpointModel)
            .putString("endpoint_key_host", toSave.endpointKeyHost)
            .putString("last_model", toSave.lastModel)
            .apply()
    }
}
