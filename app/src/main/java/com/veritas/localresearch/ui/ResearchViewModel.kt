package com.veritas.localresearch.ui

import android.app.Application
import com.veritas.localresearch.i18n.tr
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.veritas.localresearch.domain.PipelineProgress
import com.veritas.localresearch.domain.ResearchReport
import com.veritas.localresearch.domain.UnverifiedNumberSpan
import com.veritas.localresearch.domain.VerifiedClaim
import com.veritas.localresearch.llm.LlamaEngine
import com.veritas.localresearch.llm.ModelManager
import com.veritas.localresearch.llm.ModelPreset
import com.veritas.localresearch.llm.OnnxEmbedder
import com.veritas.localresearch.pipeline.DeepResearchEngine
import com.veritas.localresearch.rag.Fts5ChunkStore
import com.veritas.localresearch.scraping.SearchEngine
import com.veritas.localresearch.settings.SettingsStore
import com.veritas.localresearch.rag.HybridRetriever
import com.veritas.localresearch.rag.TextChunker
import com.veritas.localresearch.scraping.DirectFactApis
import com.veritas.localresearch.scraping.HiddenWebScraper
import com.veritas.localresearch.scraping.RobotsTxtChecker
import com.veritas.localresearch.verification.DeterministicVerifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/** Schritt im Journal mit dem freigegebenen Plan. */
private const val PLAN_STEP = "plan"

/** So oft wird ein unterbrochener Lauf ohne neuen Schritt dazwischen wieder aufgenommen. */
private const val MAX_RESUME_ATTEMPTS = 2

data class ResearchUiState(
    val queryInput: String = "",
    val maxRounds: Int = 2,
    val loadedLlmName: String? = null,
    /** Grafikkarte, auf der das Modell rechnet; leer = Prozessor. */
    val gpuInUse: String = "",
    val isEmbeddingLoaded: Boolean = false,
    val loadedEmbeddingId: String? = null,
    val rerankerLoaded: Boolean = false,
    val isModelLoading: Boolean = false,
    val downloadProgress: Map<String, Float> = emptyMap(),
    val deviceRamGb: Int = 8,
    val localGgufFiles: List<File> = emptyList(),
    val progress: PipelineProgress = PipelineProgress(),
    val streamingDraft: String = "",
    val report: ResearchReport? = null,
    val selectedClaimForSheet: VerifiedClaim? = null,
    val selectedWarningNumber: UnverifiedNumberSpan? = null,
    val showModelManager: Boolean = false,
    val showSettings: Boolean = false,
    val errorMessage: String? = null,
    /** Laufender Import eines eigenen Dokuments: Text fuer die Anzeige, sonst null. */
    val importStatus: String? = null,
    /** Ordner-Import: "Datei 3 von 17", sonst null. */
    val importBatch: String? = null,
    val showHistory: Boolean = false,
    /** Modellname auf dem Server, wenn der Server statt des lokalen Modells rechnet; sonst null. */
    val remoteModel: String? = null,
    /** Ergebnis der Verbindungspruefung: Modelle des Servers bzw. Fehlermeldung. */
    val endpointModels: List<String> = emptyList(),
    val endpointStatus: String? = null,
    val endpointChecking: Boolean = false
)

class ResearchViewModel(app: Application) : AndroidViewModel(app) {

    val modelManager = ModelManager(app)
    val settingsStore = SettingsStore(app)
    val docStore = com.veritas.localresearch.docs.LocalDocumentStore(app)
    private val sharedHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private val llamaEngine = LlamaEngine(app.applicationInfo.nativeLibraryDir)
    private val onnxEmbedder = OnnxEmbedder()
    private val reranker = com.veritas.localresearch.llm.CrossEncoderReranker()
    private val robotsChecker = RobotsTxtChecker(sharedHttpClient)
    private val webScraper = HiddenWebScraper(app, robotsChecker, settingsStore, sharedHttpClient)
    private val factApis = DirectFactApis(sharedHttpClient)
    private val ftsStore = Fts5ChunkStore()
    private val chunker = TextChunker()
    private val retriever = HybridRetriever(ftsStore, onnxEmbedder)
    private val verifier = DeterministicVerifier()
    private val remoteLlm = com.veritas.localresearch.llm.RemoteLlm({ settingsStore.current.endpoint }, sharedHttpClient)
    /** Lokales Modell oder Server, je nach Einstellung zum Zeitpunkt jedes Aufrufs. */
    private val generator = com.veritas.localresearch.llm.SwitchingGenerator(llamaEngine, remoteLlm) { settingsStore.current.endpointActive }
    private val researchEngine = DeepResearchEngine(
        generator, webScraper, factApis, chunker, retriever, verifier, settingsStore, reranker
    )

    /** Ein Sprachmodell steht bereit: Server eingetragen oder lokales Modell geladen. */
    private val llmReady: Boolean get() = settingsStore.current.endpointActive || llamaEngine.isLoaded

    private val _uiState = MutableStateFlow(
        ResearchUiState(
            deviceRamGb = modelManager.getDeviceTotalRamGb(),
            maxRounds = settingsStore.current.defaultDepth,
            localGgufFiles = modelManager.listLocalGgufFiles()
        )
    )
    val uiState: StateFlow<ResearchUiState> = _uiState.asStateFlow()

    /** Live-Liste der laufenden Recherche (Suchen, geoeffnete Seiten, Fakten). */
    val live: StateFlow<List<com.veritas.localresearch.domain.LiveEvent>> = researchEngine.live

    /** Verlauf frueherer Fragen; haelt auch Eingabe und gezeigte Antwort ueber einen Neustart der App. */
    val historyStore = com.veritas.localresearch.history.HistoryStore(app, loadAsync = true)
    val history: StateFlow<List<com.veritas.localresearch.history.HistoryEntry>> = historyStore.entries
    private var currentReportId: String? = null
    /** Erfuellt, sobald Eingabe und letzte Antwort wiederhergestellt sind (der Export wartet darauf). */
    private val restored = kotlinx.coroutines.CompletableDeferred<Unit>()
    private var saveQueryJob: Job? = null

    /** Plan, der gerade auf Freigabe wartet (Kapitel oder Suchanfragen), sonst null. */
    private val _planDraft = MutableStateFlow<com.veritas.localresearch.domain.ResearchPlan?>(null)
    val planDraft: StateFlow<com.veritas.localresearch.domain.ResearchPlan?> = _planDraft
    @Volatile private var planAnswer: kotlinx.coroutines.CompletableDeferred<com.veritas.localresearch.domain.ResearchPlan?>? = null

    private var activeResearchJob: Job? = null
    /** Laufender Import oder Ueberblick, damit Stopp (auch aus der Benachrichtigung) ihn abbrechen kann. */
    private var importJob: Job? = null
    private val loadModelMutex = kotlinx.coroutines.sync.Mutex()
    /** Verhindert, dass der Embedding-Wechsel mitten in einem Import laeuft (sonst falscher embedderTag bei den Vektoren). */
    private val embeddingMutex = kotlinx.coroutines.sync.Mutex()
    private val _gpuName = MutableStateFlow("")
    /** Verfuegbare Grafikkarte (Vulkan), leer auf Android oder ohne passende Karte; asynchron auf IO ermittelt. */
    val gpuName: StateFlow<String> = _gpuName

    /** Journal des laufenden Recherchelaufs; bleibt auf der Festplatte, wenn die App mitten im Lauf endet. */
    @Volatile private var activeJournal: com.veritas.localresearch.pipeline.RunJournal? = null
    private val journalDir: java.io.File get() = java.io.File(getApplication<Application>().filesDir, "resume")

    init {
        restoreSession()
        autoLoadAvailableModels()
        resumeIfPending()
        viewModelScope.launch(Dispatchers.IO) {
            _gpuName.value = llamaEngine.gpuName()
        }
        viewModelScope.launch {
            settingsStore.state.collect { s ->
                _uiState.update { it.copy(remoteModel = if (s.endpointActive) s.endpointModel.trim() else null) }
            }
        }
    }

    /** Adresse und Schluessel pruefen und die Modelle des Servers holen. */
    /** Noch ungebundenen Schluessel an die jetzige Serveradresse binden, bevor er zum ersten Mal gesendet wird. */
    private fun bindEndpointKey() {
        val s = settingsStore.current
        if (s.endpointKey.isNotEmpty() && s.endpointKeyHost.isEmpty() && s.withBoundKey() != s) updateSettings { it.withBoundKey() }
    }

    fun checkEndpoint() {
        bindEndpointKey()
        val cfg = settingsStore.current.endpoint
        if (cfg.baseUrl.isBlank()) return
        _uiState.update { it.copy(endpointChecking = true, endpointStatus = null) }
        viewModelScope.launch {
            val res = runCatching { remoteLlm.listModels(cfg) }
            // Veraltete Antwort verwerfen, falls der Nutzer die URL inzwischen geaendert hat; der Ladekreis endet trotzdem
            if (settingsStore.current.endpoint.baseUrl != cfg.baseUrl) {
                _uiState.update { it.copy(endpointChecking = false) }
                return@launch
            }
            _uiState.update { s ->
                res.fold(
                    { m -> s.copy(endpointChecking = false, endpointModels = m, endpointStatus = tr("endpoint_ok", m.size)) },
                    { e -> s.copy(endpointChecking = false, endpointModels = emptyList(), endpointStatus = tr("endpoint_fail", e.message ?: e.javaClass.simpleName)) }
                )
            }
        }
    }

    /**
     * Eingabe und zuletzt gezeigte Antwort zurueckholen. Beendet Android die App im Hintergrund (das Modell belegt
     * viel Speicher, etwa waehrend die Dateiauswahl fuer den Export offen ist), sind Frage und Antwort danach noch da.
     */
    private fun restoreSession() {
        viewModelScope.launch {
            try {
                val (cur, report) = withContext(Dispatchers.IO) {
                    val c = historyStore.loadCurrent()
                    c to c.reportId?.let { historyStore.load(it) }
                }
                // Hat der Nutzer schon eine Recherche gestartet, bleibt sie stehen
                if (_uiState.value.progress.isRunning || activeResearchJob?.isActive == true) return@launch
                currentReportId = report?.let { cur.reportId }
                _uiState.update { s ->
                    if (s.progress.isRunning) return@update s
                    s.copy(
                        queryInput = s.queryInput.ifEmpty { cur.query },
                        report = s.report ?: report,
                        progress = if (s.report == null && report != null) restoredProgress(report) else s.progress
                    )
                }
            } finally {
                restored.complete(Unit)
            }
        }
    }

    /**
     * Endete die App mitten in einer Recherche (geschlossen, vom System beendet, Absturz), startet sie den Lauf mit
     * Frage und Einstellungen von damals neu. Alles schon Erledigte kommt aus dem Journal, die KI macht dort weiter.
     */
    private fun resumeIfPending() {
        viewModelScope.launch {
            restored.await()
            val j = withContext(Dispatchers.IO) { com.veritas.localresearch.pipeline.RunJournal.open(journalDir) } ?: return@launch
            // Ein Lauf, der die App jedes Mal an derselben Stelle beendet, wird nach zwei Versuchen aufgegeben
            if (withContext(Dispatchers.IO) { j.nextAttempt() } > MAX_RESUME_ATTEMPTS) {
                android.util.Log.w("VeritasResume", "aufgegeben nach $MAX_RESUME_ATTEMPTS Versuchen")
                withContext(Dispatchers.IO) { j.discard() }
                return@launch
            }
            // Sprachmodell und Suchmodelle vom Start abwarten (hoechstens 5 Minuten)
            suspend fun awaitModels() {
                for (i in 0 until 600) {
                    val embOk = _uiState.value.isEmbeddingLoaded || modelManager.presets.none { it.isEmbedding && modelManager.isPresetInstalled(it) }
                    if (autorunRequested || (llmReady && !_uiState.value.isModelLoading && embOk)) break
                    delay(500)
                }
            }
            awaitModels()
            val m = j.meta
            fun str(k: String) = (m[k] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
            // Dasselbe Modell wie beim Abbruch, sonst passen die gespeicherten Antworten nicht
            val model = str("model")
            if (!autorunRequested && model.isNotEmpty() && !settingsStore.current.endpointActive && llamaEngine.loadedModelName != model) {
                val f = java.io.File(modelManager.modelsDir, java.io.File(model).name)
                if (f.isFile) {
                    delay(300)
                    loadLlmFile(f, remember = false)
                    delay(300)
                    awaitModels()
                }
            }
            if (autorunRequested || !llmReady || _uiState.value.progress.isRunning || activeResearchJob?.isActive == true) return@launch
            str("ui").takeIf { it != settingsStore.current.uiLanguage }?.let { ui -> updateSettingsForRun { it.copy(uiLanguage = ui) } }
            val question = str("question")
            if (question.isBlank()) { withContext(Dispatchers.IO) { j.discard() }; return@launch }
            val mode = com.veritas.localresearch.settings.SourceMode.entries.firstOrNull { it.name == str("mode") }
            val length = com.veritas.localresearch.settings.AnswerLength.entries.firstOrNull { it.name == str("length") }
            val words = str("words").toIntOrNull()
            updateSettingsForRun { s ->
                s.copy(
                    sourceMode = mode ?: s.sourceMode,
                    answerLength = length ?: s.answerLength,
                    answerWords = words ?: s.answerWords
                )
            }
            val docIds = (m["docs"] as? kotlinx.serialization.json.JsonArray)?.map { (it as kotlinx.serialization.json.JsonPrimitive).content }.orEmpty().toSet()
            if (docIds.isNotEmpty()) {
                for (i in 0 until 40) { if (docStore.docs.value.any { it.id in docIds }) break; delay(250) }
                docStore.docs.value.forEach { d -> docStore.setSelected(d.id, d.id in docIds) }
            }
            _uiState.update { it.copy(queryInput = question, maxRounds = (str("rounds").toIntOrNull() ?: it.maxRounds).coerceIn(1, 3)) }
            android.util.Log.i("VeritasResume", "Fortsetzen mit ${j.size} gespeicherten Schritten")
            startResearch(resume = j)
        }
    }

    private fun saveCurrentSoon() {
        saveQueryJob?.cancel()
        saveQueryJob = viewModelScope.launch {
            delay(400)
            val c = com.veritas.localresearch.history.HistoryStore.Current(_uiState.value.queryInput, currentReportId)
            withContext(Dispatchers.IO) { historyStore.saveCurrent(c) }
        }
    }

    /** Fortschrittskarte einer gespeicherten Antwort: Ergebnis ohne Rundenzaehler. */
    private fun restoredProgress(r: ResearchReport) = PipelineProgress(
        currentRound = 0, maxRounds = 0, chapters = true, isRunning = false,
        stageTitle = tr("done_verified"),
        scrapedDomains = r.verifiedClaims.map { it.chunk.domain }.distinct(),
        chunkCount = r.totalChunksIndexed,
        verifiedClaimsCount = r.verifiedClaims.size,
        rejectedClaimsCount = r.rejectedClaimCount
    )

    fun toggleHistory(show: Boolean) = _uiState.update { it.copy(showHistory = show) }

    /** Fruehere Frage samt Antwort wieder anzeigen. */
    fun openHistory(id: String) {
        if (_uiState.value.progress.isRunning) return
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { historyStore.load(id) }
            if (r == null) {
                _uiState.update { it.copy(errorMessage = tr("history_missing")) }
                withContext(Dispatchers.IO) { historyStore.remove(id) }
                return@launch
            }
            currentReportId = id
            _uiState.update { it.copy(queryInput = r.question, report = r, showHistory = false, streamingDraft = "",
                progress = restoredProgress(r)) }
            saveCurrentSoon()
        }
    }

    fun removeHistory(id: String) {
        viewModelScope.launch(Dispatchers.IO) { historyStore.remove(id) }
    }

    fun clearHistory() {
        viewModelScope.launch(Dispatchers.IO) { historyStore.clear() }
    }

    /** Antwort des Nutzers auf den gezeigten Plan: geaenderter Plan oder null (Abbruch). */
    fun answerPlan(plan: com.veritas.localresearch.domain.ResearchPlan?) {
        planAnswer?.complete(plan)
    }

    private suspend fun askPlan(plan: com.veritas.localresearch.domain.ResearchPlan): com.veritas.localresearch.domain.ResearchPlan? {
        val d = kotlinx.coroutines.CompletableDeferred<com.veritas.localresearch.domain.ResearchPlan?>()
        planAnswer = d
        _planDraft.value = plan
        BackgroundWork.hooks?.progress(tr("bg_research", plan.question.take(60)), tr("plan_waiting"))
        return try { d.await() } finally { _planDraft.value = null; planAnswer = null }
    }

    private fun autoLoadAvailableModels() {
        viewModelScope.launch {
            // Gewaehltes Embedding-Modell, sonst irgendein installiertes
            modelManager.presets.firstOrNull { it.isReranker && modelManager.isPresetInstalled(it) }?.let { rp ->
                val ok = reranker.load(modelManager.getFile(rp), modelManager.getVocabFile(rp))
                _uiState.update { it.copy(rerankerLoaded = ok) }
            }
            val embeddings = modelManager.presets.filter { it.isEmbedding }
            val embPreset = embeddings.firstOrNull { it.id == settingsStore.current.embeddingPresetId && modelManager.isPresetInstalled(it) }
                ?: embeddings.firstOrNull { modelManager.isPresetInstalled(it) }
            if (embPreset != null) {
                val ok = onnxEmbedder.load(modelManager.getFile(embPreset), modelManager.getVocabFile(embPreset))
                _uiState.update { it.copy(isEmbeddingLoaded = ok, loadedEmbeddingId = if (ok) embPreset.id else null) }
            }

            // Zuletzt gewaehltes Modell, sonst das erste vorhandene
            val local = modelManager.listLocalGgufFiles()
            val firstGguf = local.firstOrNull { it.name == settingsStore.current.lastModel } ?: local.firstOrNull()
            if (firstGguf != null) {
                loadLlmFile(firstGguf, remember = false)
            } else if (!settingsStore.current.endpointActive) {
                _uiState.update { it.copy(showModelManager = true) }
            }
        }
    }

    fun onQueryChange(text: String) {
        _uiState.update { it.copy(queryInput = text) }
        saveCurrentSoon()
    }

    fun onMaxRoundsChange(rounds: Int) {
        _uiState.update { it.copy(maxRounds = rounds.coerceIn(1, 3)) }
    }

    fun toggleSettings(show: Boolean) {
        _uiState.update { it.copy(showSettings = show) }
    }

    fun updateSettings(transform: (com.veritas.localresearch.settings.AppSettings) -> com.veritas.localresearch.settings.AppSettings) =
        settingsStore.update(transform = transform)

    /** Einstellung nur fuer diesen Testlauf (Startparameter), die gespeicherten Einstellungen bleiben unberuehrt. */
    fun updateSettingsForRun(transform: (com.veritas.localresearch.settings.AppSettings) -> com.veritas.localresearch.settings.AppSettings) =
        settingsStore.update(persist = false, transform = transform)

    /** Grafikkarte an oder aus; das geladene Modell wird dafuer neu geladen. */
    fun setUseGpu(on: Boolean) {
        settingsStore.update { it.copy(useGpu = on) }
        val name = llamaEngine.loadedModelName ?: return
        loadLlmFile(java.io.File(modelManager.modelsDir, name))
    }

    fun engineCooldownUntil(engine: SearchEngine): Long = webScraper.engineCooldownUntil(engine)
    fun clearEngineCooldown(engine: SearchEngine) = webScraper.clearEngineCooldown(engine)

    // Captcha selbst loesen (nur mit eingebautem Browser)
    val challengedEngines: StateFlow<Set<SearchEngine>> = webScraper.challenged
    val canSolveCaptcha: Boolean get() = webScraper.canSolveCaptcha
    val browserUserAgent: String get() = webScraper.browserUserAgent
    fun captchaUrl(engine: SearchEngine): String = webScraper.captchaUrl(engine)
    fun captchaSolved(engine: SearchEngine) = webScraper.captchaSolved(engine)
    private val _captchaFor = MutableStateFlow<SearchEngine?>(null)
    /** Suchmaschine, deren Test gerade im sichtbaren Browserfenster offen ist. */
    val captchaFor: StateFlow<SearchEngine?> = _captchaFor
    fun openCaptcha(engine: SearchEngine?) { _captchaFor.value = engine }

    fun toggleModelManager(show: Boolean) {
        _uiState.update {
            it.copy(
                showModelManager = show,
                localGgufFiles = modelManager.listLocalGgufFiles()
            )
        }
    }

    fun openCitationSheet(claim: VerifiedClaim?) {
        _uiState.update { it.copy(selectedClaimForSheet = claim) }
    }

    fun openNumberWarning(span: UnverifiedNumberSpan?) {
        _uiState.update { it.copy(selectedWarningNumber = span) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun downloadPreset(preset: ModelPreset) {
        // Doppelte parallele Downloads derselben Datei verhindern
        if (preset.id in _uiState.value.downloadProgress) return
        viewModelScope.launch {
            _uiState.update { it.copy(downloadProgress = it.downloadProgress + (preset.id to 0.01f), errorMessage = null) }
            try {
                val result = modelManager.downloadPreset(preset) { pct ->
                    _uiState.update { it.copy(downloadProgress = it.downloadProgress + (preset.id to pct)) }
                }
                _uiState.update {
                    it.copy(
                        downloadProgress = it.downloadProgress - preset.id,
                        localGgufFiles = modelManager.listLocalGgufFiles()
                    )
                }
                result.onSuccess { file ->
                    if (preset.isEmbedding || preset.isReranker) {
                        loadEmbeddingPreset(preset)
                    } else {
                        loadLlmFile(file)
                    }
                }.onFailure { err ->
                    _uiState.update { it.copy(errorMessage = tr("err_download", err.message)) }
                }
            } catch (e: CancellationException) {
                _uiState.update { it.copy(downloadProgress = it.downloadProgress - preset.id) }
                throw e
            }
        }
    }

    fun loadEmbeddingPreset(preset: ModelPreset) {
        if (preset.isReranker) {
            viewModelScope.launch {
                val ok = reranker.load(modelManager.getFile(preset), modelManager.getVocabFile(preset))
                _uiState.update { it.copy(rerankerLoaded = ok, errorMessage = if (!ok) tr("err_reranker") else null) }
            }
            return
        }
        viewModelScope.launch {
            val ok = embeddingMutex.withLock { onnxEmbedder.load(modelManager.getFile(preset), modelManager.getVocabFile(preset)) }
            if (ok) settingsStore.update { it.copy(embeddingPresetId = preset.id) }
            _uiState.update {
                it.copy(
                    isEmbeddingLoaded = ok,
                    loadedEmbeddingId = if (ok) preset.id else null,
                    errorMessage = if (!ok) tr("err_embedding") else null
                )
            }
        }
    }

    fun importLocalGguf(uri: Uri, name: String) {
        viewModelScope.launch {
            val res = modelManager.importLocalGguf(uri, name)
            res.onSuccess { file ->
                _uiState.update { it.copy(localGgufFiles = modelManager.listLocalGgufFiles()) }
                loadLlmFile(file)
            }.onFailure { err ->
                _uiState.update { it.copy(errorMessage = tr("err_import", err.message)) }
            }
        }
    }

    fun loadLlmFile(file: File, remember: Boolean = true) {
        viewModelScope.launch {
            loadModelMutex.withLock {
                // Laufende Recherche vor Modellwechsel sauber stoppen
                val prev = activeResearchJob
                if (prev?.isActive == true) {
                    generator.cancelGeneration()
                    prev.cancelAndJoin()
                }
                _uiState.update {
                    it.copy(
                        isModelLoading = true,
                        errorMessage = null,
                        progress = it.progress.copy(isRunning = false)
                    )
                }
                llamaEngine.useGpu = settingsStore.current.useGpu
                val ok = llamaEngine.loadModel(file, nCtx = 4096)
                if (ok && remember && settingsStore.current.lastModel != file.name) updateSettings { it.copy(lastModel = file.name) }
                _uiState.update {
                    it.copy(
                        isModelLoading = false,
                        loadedLlmName = llamaEngine.loadedModelName,
                        gpuInUse = llamaEngine.gpuInUse,
                        errorMessage = if (!ok) tr("err_gguf") else null
                    )
                }
            }
        }
    }

    /** [resume]: unterbrochener Lauf, dessen Journal weiterverwendet wird; sonst beginnt ein neues. */
    fun startResearch(resume: com.veritas.localresearch.pipeline.RunJournal? = null) {
        val question = _uiState.value.queryInput.trim()
        if (question.isBlank() || _uiState.value.importStatus != null) return
        if (settingsStore.current.useEndpoint) bindEndpointKey()
        val mode = settingsStore.current.sourceMode
        val docs = if (mode == com.veritas.localresearch.settings.SourceMode.WEB) emptyList() else docStore.docs.value.filter { it.selected }
        if (mode == com.veritas.localresearch.settings.SourceMode.DOCS && docs.isEmpty()) {
            _uiState.update { it.copy(errorMessage = tr("need_doc")) }
            return
        }
        if (!llmReady) {
            _uiState.update {
                it.copy(showModelManager = true, errorMessage = tr("need_model"))
            }
            return
        }

        val previousJob = activeResearchJob
        // Sofort abbrechen: die laufende Generierung sieht das beim naechsten Token und endet
        previousJob?.cancel()
        generator.cancelGeneration()
        // Beim Fortsetzen gilt, was der unterbrochene Lauf wollte: hat er nicht gefragt, fragt auch das Fortsetzen nicht
        val approve = (resume?.meta?.get("approve") as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull()
            ?: (settingsStore.current.confirmPlan && !autorunActive)
        currentReportId = null
        saveCurrentSoon()
        // Frueheres Journal schliessen, damit ein abgebrochener Lauf nicht mehr hineinschreibt
        val oldJournal = activeJournal.takeIf { it !== resume }
        oldJournal?.discard()
        val runMeta = kotlinx.serialization.json.buildJsonObject {
            put("question", kotlinx.serialization.json.JsonPrimitive(question))
            put("rounds", kotlinx.serialization.json.JsonPrimitive(_uiState.value.maxRounds.toString()))
            put("mode", kotlinx.serialization.json.JsonPrimitive(mode.name))
            put("length", kotlinx.serialization.json.JsonPrimitive(settingsStore.current.answerLength.name))
            put("words", kotlinx.serialization.json.JsonPrimitive(settingsStore.current.answerWords.toString()))
            put("docs", kotlinx.serialization.json.JsonArray(docs.map { kotlinx.serialization.json.JsonPrimitive(it.id) }))
            put("model", kotlinx.serialization.json.JsonPrimitive(if (settingsStore.current.endpointActive) "" else llamaEngine.loadedModelName.orEmpty()))
            put("ui", kotlinx.serialization.json.JsonPrimitive(settingsStore.current.uiLanguage))
            put("approve", kotlinx.serialization.json.JsonPrimitive(approve.toString()))
        }

        activeResearchJob = viewModelScope.launch {
            // Sicherstellen, dass der vorherige Lauf beendet ist, bevor chunker/retriever geleert werden
            previousJob?.cancelAndJoin()
            val journal = resume ?: runCatching {
                withContext(Dispatchers.IO) { com.veritas.localresearch.pipeline.RunJournal.start(journalDir, runMeta) }
            }.onFailure { android.util.Log.w("VeritasResume", "Journal", it) }.getOrNull()
            activeJournal = journal
            // Freigegebener Plan steht im Journal: beim Fortsetzen nicht noch einmal fragen
            val planStep: (suspend (com.veritas.localresearch.domain.ResearchPlan) -> com.veritas.localresearch.domain.ResearchPlan?)? =
                if (approve || journal?.get(PLAN_STEP) != null) { p ->
                    journal?.get(PLAN_STEP)?.let { com.veritas.localresearch.pipeline.RunJournal.decodePlan(it) }
                        ?: askPlan(p).also { a -> if (a != null) journal?.put(PLAN_STEP, com.veritas.localresearch.pipeline.RunJournal.encodePlan(a)) }
                } else null

            _uiState.update {
                it.copy(
                    report = null,
                    streamingDraft = "",
                    errorMessage = null,
                    progress = PipelineProgress(
                        currentRound = 1,
                        maxRounds = it.maxRounds,
                        isRunning = true,
                        stageTitle = tr(if (resume != null) "resuming" else "starting")
                    )
                )
            }

            val streamLock = Any()
            val streamBuffer = StringBuilder()
            var lastUiPushMs = 0L
            var lastNotifyMs = 0L
            val shortQ = question.take(60)
            val bgRun = BackgroundWork.hooks?.started(tr("bg_research", shortQ)) ?: -1

            try {
                // Jsoup, Chunking, BM25 und Verifikation laufen abseits des UI-Threads
                val report = withContext(Dispatchers.Default) { researchEngine.runResearch(
                    question = question,
                    maxRounds = _uiState.value.maxRounds,
                    onProgress = { p ->
                        _uiState.update { it.copy(progress = p) }
                        val now = System.currentTimeMillis()
                        if (p.isRunning && now - lastNotifyMs >= 1500L) {
                            lastNotifyMs = now
                            BackgroundWork.hooks?.progress(tr("bg_research", shortQ), p.stageTitle)
                        }
                    },
                    onStreamToken = { tok ->
                        val now = System.currentTimeMillis()
                        val snapshot: String? = synchronized(streamLock) {
                            streamBuffer.append(tok)
                            if (now - lastUiPushMs >= 55L || tok.contains('\n')) {
                                lastUiPushMs = now
                                streamBuffer.toString()
                            } else {
                                null
                            }
                        }
                        if (snapshot != null) {
                            _uiState.update { it.copy(streamingDraft = snapshot) }
                        }
                    },
                    docs = docs,
                    docStore = docStore,
                    useWeb = mode != com.veritas.localresearch.settings.SourceMode.DOCS,
                    approvePlan = planStep,
                    runJournal = journal
                ) }
                // Fertig: nichts mehr fortzusetzen
                journal?.let { j -> withContext(Dispatchers.IO) { j.discard() } }
                _uiState.update { it.copy(report = report, streamingDraft = "") }
                // In den Verlauf; die Antwort bleibt auch nach einem Neustart der App sichtbar
                runCatching { withContext(Dispatchers.IO) { historyStore.add(report) } }
                    .onSuccess { currentReportId = it; saveCurrentSoon() }
                    .onFailure { android.util.Log.w("VeritasHistory", "speichern", it) }
                BackgroundWork.hooks?.finished(tr("answer_ready"), shortQ, bgRun)
            } catch (e: CancellationException) {
                BackgroundWork.hooks?.finished("", "", bgRun)
                _uiState.update {
                    it.copy(
                        streamingDraft = "",
                        progress = it.progress.copy(isRunning = false, stageTitle = tr("stopped"))
                    )
                }
                throw e
            } catch (e: Exception) {
                // Ein Fehler wuerde beim Fortsetzen wiederkommen: Journal verwerfen
                journal?.let { j -> withContext(NonCancellable + Dispatchers.IO) { j.discard() } }
                BackgroundWork.hooks?.finished(tr("bg_aborted"), e.message.orEmpty().take(200), bgRun)
                _uiState.update {
                    it.copy(
                        streamingDraft = "",
                        progress = it.progress.copy(isRunning = false, stageTitle = tr("aborted")),
                        errorMessage = tr("err_pipeline", e.message)
                    )
                }
            }
        }
    }

    /**
     * Eigenes Dokument laden: Text lesen, Abschnitte bilden und Vektoren vorab berechnen, damit die erste Frage
     * nicht warten muss. Laeuft wie eine Recherche im Vordergrunddienst weiter, wenn die App geschlossen wird.
     */
    fun importDocument(uri: Uri) {
        if (_uiState.value.importStatus != null || _uiState.value.progress.isRunning) return
        val app = getApplication<Application>()
        _uiState.update { it.copy(importStatus = tr("reading", tr("document")), errorMessage = null) }
        importJob = viewModelScope.launch {
            val name = withContext(Dispatchers.IO) {
                runCatching {
                    app.contentResolver.query(uri, null, null, null, null)?.use { c ->
                        val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (c.moveToFirst() && i >= 0) c.getString(i) else null
                    }
                }.getOrNull()
            } ?: uri.lastPathSegment?.substringAfterLast('/') ?: tr("document")
            importBytes(name) { readUri(uri, null) }
        }
    }

    /**
     * Ganzen Ordner importieren: alle unterstuetzten Dateien samt Unterordnern, nacheinander.
     * Der Vordergrunddienst wird einmal fuer den gesamten Ordner gestartet (verhindert Android 12+ ForegroundServiceStartNotAllowedException).
     */
    fun importFolder(tree: Uri) {
        if (_uiState.value.importStatus != null || _uiState.value.progress.isRunning) return
        val app = getApplication<Application>()
        _uiState.update { it.copy(importStatus = tr("folder_scan"), errorMessage = null) }
        importJob = viewModelScope.launch {
            val files = withContext(Dispatchers.IO) {
                runCatching { com.veritas.localresearch.docs.FolderFiles.list(app, tree) }
                    .onFailure { android.util.Log.w("VeritasImport", "folder", it) }.getOrDefault(emptyList())
            }
            // Gleichnamige Dateien aus verschiedenen Unterordnern unterscheidet die Groesse
            val docs = docStore.docs.value
            val todo = files.filter { f ->
                docs.none { d -> d.fileName == f.name && (d.bytes < 0 || f.size < 0 || d.bytes == f.size) }
            }
            if (todo.isEmpty()) {
                _uiState.update { it.copy(importStatus = null, errorMessage = tr(if (files.isEmpty()) "folder_empty" else "folder_nothing_new")) }
                return@launch
            }
            val failed = ArrayList<String>()
            val bgRun = BackgroundWork.hooks?.started(tr("bg_doc", tr("folder_progress", 1, todo.size))) ?: -1
            try {
                for ((i, f) in todo.withIndex()) {
                    _uiState.update { it.copy(importBatch = tr("folder_progress", i + 1, todo.size)) }
                    if (!importBytes(f.name, guide = false, manageService = false, clearStatus = false) {
                            readUri(f.uri, f.size.takeIf { it > 0 })
                        }) {
                        failed.add(f.name)
                    }
                }
            } finally {
                BackgroundWork.hooks?.finished("", "", bgRun)
                _uiState.update { it.copy(importBatch = null, importStatus = null) }
            }
            if (failed.isNotEmpty()) _uiState.update {
                it.copy(errorMessage = tr("folder_failed", todo.size - failed.size, todo.size, failed.take(5).joinToString(", ")))
            }
        }
    }

    /** Inhalt einer Datei lesen, hoechstens [com.veritas.localresearch.docs.LocalDocumentStore.MAX_BYTES]. */
    private suspend fun readUri(uri: Uri, knownSize: Long?): ByteArray {
        val app = getApplication<Application>()
        return withContext(Dispatchers.IO) {
            val max = com.veritas.localresearch.docs.LocalDocumentStore.MAX_BYTES
            val size = knownSize ?: runCatching {
                app.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val i = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (c.moveToFirst() && i >= 0 && !c.isNull(i)) c.getLong(i) else null
                }
            }.getOrNull()
            if (size != null && size > max) error(tr("file_too_big_mb", max / 1024 / 1024))
            // Immer bis EOF (max. MAX_BYTES) lesen, damit ungenaue OpenableColumns.SIZE Dateien nicht still abschneiden
            app.contentResolver.openInputStream(uri)?.use { inp -> readCapped(inp, size, max) } ?: error(tr("file_unreadable"))
        }
    }

    /**
     * Liest bis zum Ende, hoechstens [max] Bytes. Mit bekannter Groesse landet die Datei direkt in einem passenden
     * Puffer (eine Kopie statt drei bei grossen Dateien); stimmt die Angabe nicht, waechst der Puffer nach.
     */
    private fun readCapped(inp: java.io.InputStream, size: Long?, max: Long): ByteArray {
        var buf = ByteArray((size ?: (1L shl 20)).coerceIn(8192L, max).toInt())
        var total = 0
        while (true) {
            if (total == buf.size) {
                val probe = inp.read()
                if (probe < 0) break
                if (total + 1L > max) error(tr("file_too_big"))
                buf = buf.copyOf((buf.size.toLong() * 2).coerceAtMost(max).toInt().coerceAtLeast(total + 1))
                buf[total++] = probe.toByte()
                continue
            }
            val n = inp.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        return if (total == buf.size) buf else buf.copyOf(total)
    }

    private suspend fun importBytes(
        name: String,
        guide: Boolean = true,
        manageService: Boolean = true,
        clearStatus: Boolean = true,
        read: suspend () -> ByteArray
    ): Boolean {
        _uiState.update { it.copy(importStatus = tr("reading", name), errorMessage = null) }
        val bgRun = if (manageService) BackgroundWork.hooks?.started(tr("bg_doc", name.take(60))) ?: -1 else -1
        try {
            val doc = docStore.import(name, read()) { s ->
                _uiState.update { it.copy(importStatus = s) }
                BackgroundWork.hooks?.progress(tr("bg_doc", name.take(60)), s)
            }.getOrElse { e ->
                android.util.Log.w("VeritasImport", "$name", e)
                _uiState.update { it.copy(errorMessage = "$name: ${e.message}") }
                if (manageService) BackgroundWork.hooks?.finished("", "", bgRun)
                return false
            }
            embeddingMutex.withLock {
            if (onnxEmbedder.isReady) {
                val chunks = withContext(Dispatchers.Default) { docStore.chunkTree(doc, TextChunker()).children }
                _uiState.update { it.copy(importStatus = tr("preparing", doc.title, chunks.size)) }
                BackgroundWork.hooks?.progress(tr("bg_doc", name.take(60)), tr("bg_indexing", chunks.size))
                val vectors = withContext(Dispatchers.Default) {
                    retriever.embedChunks(chunks) { k, n ->
                        if (k % 256 < 16 || k == n) {
                            _uiState.update { it.copy(importStatus = tr("indexing", doc.title, k, n)) }
                            BackgroundWork.hooks?.progress(tr("bg_doc", name.take(60)), tr("bg_indexed", k, n))
                        }
                    }
                }
                withContext(Dispatchers.IO) { docStore.saveVectors(doc.id, retriever.embedderTag, chunks, vectors) }
            }
            }
            if (guide && llmReady) buildGuide(doc, name)
            if (manageService) BackgroundWork.hooks?.finished("", "", bgRun)
            return true
        } catch (e: CancellationException) {
            if (manageService) BackgroundWork.hooks?.finished("", "", bgRun)
            throw e
        } catch (e: OutOfMemoryError) {
            android.util.Log.w("VeritasImport", name, e)
            _uiState.update { it.copy(errorMessage = tr("oom", name)) }
            if (manageService) BackgroundWork.hooks?.finished("", "", bgRun)
            return false
        } catch (e: Exception) {
            android.util.Log.w("VeritasImport", name, e)
            _uiState.update { it.copy(errorMessage = "$name: ${e.message}") }
            if (manageService) BackgroundWork.hooks?.finished("", "", bgRun)
            return false
        } finally {
            if (clearStatus) _uiState.update { it.copy(importStatus = null) }
        }
    }

    /** Kurzfassung und Fragevorschlaege; Fortschritt in der Importzeile und in der Benachrichtigung. */
    private suspend fun buildGuide(doc: com.veritas.localresearch.docs.LocalDoc, name: String) {
        _uiState.update { it.copy(importStatus = tr("guide_making", doc.title)) }
        val (summary, questions) = withContext(Dispatchers.Default) {
            researchEngine.sourceGuide(doc, docStore) { p ->
                _uiState.update { it.copy(importStatus = tr("guide_progress", doc.title, p.stageTitle)) }
                BackgroundWork.hooks?.progress(tr("bg_doc", name.take(60)), tr("bg_guide", p.stageTitle))
            }
        }
        withContext(Dispatchers.IO) { docStore.setGuide(doc.id, summary, questions) }
    }

    /** Ueberblick fuer ein Dokument nachtraeglich erstellen (z. B. wenn beim Import kein Modell geladen war). */
    fun createGuide(id: String) {
        val doc = docStore.docs.value.firstOrNull { it.id == id } ?: return
        if (_uiState.value.importStatus != null || _uiState.value.progress.isRunning) return
        if (!llmReady) {
            _uiState.update { it.copy(showModelManager = true, errorMessage = tr("need_model")) }
            return
        }
        _uiState.update { it.copy(importStatus = tr("guide_making", doc.title), errorMessage = null) }
        importJob = viewModelScope.launch {
            val bgRun = BackgroundWork.hooks?.started(tr("bg_doc", doc.title.take(60))) ?: -1
            try {
                buildGuide(doc, doc.title)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = tr("err_guide", e.message)) }
            } finally {
                BackgroundWork.hooks?.finished("", "", bgRun)
                _uiState.update { it.copy(importStatus = null) }
            }
        }
    }

    fun removeDocument(id: String) { viewModelScope.launch(Dispatchers.IO) { docStore.remove(id) } }
    fun selectDocument(id: String, selected: Boolean) { viewModelScope.launch(Dispatchers.IO) { docStore.setSelected(id, selected) } }

    /** Testlauf ueber Intent: der Plan wird ohne Rueckfrage uebernommen. */
    @Volatile private var autorunActive = false
    @Volatile private var autorunRequested = false

    /** Debug-Testlauf: Modell laden, Frage stellen, Bericht als JSON nach files/autorun/<tag>.json schreiben. */
    fun autorun(question: String, modelFileName: String, depth: Int, tag: String, docPath: String? = null, sources: String? = null): Job {
        // Ein Testlauf ersetzt einen unterbrochenen Lauf, statt mit dessen Fortsetzung zu konkurrieren
        autorunRequested = true
        return viewModelScope.launch {
            withContext(Dispatchers.IO) { com.veritas.localresearch.pipeline.RunJournal.open(journalDir)?.discard() }
            val safeTag = File(tag).name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "run" }
            val dir = File(getApplication<Application>().filesDir, "autorun").apply { mkdirs() }
            val out = File(dir, "$safeTag.json")
            out.delete()
            // Warten, bis das Embedding-Modell vom Start fertig geladen ist
            for (i in 0 until 120) {
                val embOk = _uiState.value.isEmbeddingLoaded || modelManager.presets.none { it.isEmbedding && modelManager.isPresetInstalled(it) }
                val rrOk = _uiState.value.rerankerLoaded || modelManager.presets.none { it.isReranker && modelManager.isPresetInstalled(it) }
                if (embOk && rrOk) break
                delay(500)
            }
            // Laufendes Autoload des ersten Modells abwarten, statt parallel ein zweites zu starten
            delay(300)
            for (i in 0 until 600) { if (!_uiState.value.isModelLoading) break; delay(500) }
            if (modelFileName.isNotBlank() && !settingsStore.current.endpointActive) {
                val safeModel = File(modelFileName).name
                val f = File(modelManager.modelsDir, safeModel)
                if (llamaEngine.loadedModelName != f.name) {
                    loadModelMutex.withLock {
                        _uiState.update { it.copy(isModelLoading = true) }
                        llamaEngine.useGpu = settingsStore.current.useGpu
                        val ok = llamaEngine.loadModel(f, nCtx = 4096)
                        _uiState.update { it.copy(isModelLoading = false, loadedLlmName = llamaEngine.loadedModelName, gpuInUse = llamaEngine.gpuInUse) }
                        if (!ok) { out.writeText("{\"error\":\"model load failed\"}"); return@launch }
                    }
                }
            }
            sources?.let { n -> com.veritas.localresearch.settings.SourceMode.entries.firstOrNull { it.name == n } }
                ?.let { m -> settingsStore.update(persist = false) { it.copy(sourceMode = m) } }
            // Testdokument einmalig laden, danach nur dieses auswaehlen
            if (!docPath.isNullOrBlank()) {
                val f = File(docPath)
                if (f.isFile && docStore.docs.value.none { it.fileName == f.name }) importBytes(f.name) { withContext(Dispatchers.IO) { f.readBytes() } }
                docStore.docs.value.forEach { d -> docStore.setSelected(d.id, d.fileName == f.name) }
            }
            _uiState.update { it.copy(queryInput = question, maxRounds = depth.coerceIn(1, 3)) }
            autorunActive = true
            startResearch()
            autorunActive = false
            activeResearchJob?.join()
            val r = _uiState.value.report
            val json = kotlinx.serialization.json.buildJsonObject {
                put("question", kotlinx.serialization.json.JsonPrimitive(question))
                put("model", kotlinx.serialization.json.JsonPrimitive(generator.loadedModelName.orEmpty()))
                put("gpu", kotlinx.serialization.json.JsonPrimitive(llamaEngine.gpuInUse))
                put("embedding", kotlinx.serialization.json.JsonPrimitive(_uiState.value.loadedEmbeddingId.orEmpty()))
                put("reranker", kotlinx.serialization.json.JsonPrimitive(_uiState.value.rerankerLoaded))
                put("depth", kotlinx.serialization.json.JsonPrimitive(depth))
                put("error", kotlinx.serialization.json.JsonPrimitive(_uiState.value.errorMessage.orEmpty()))
                if (r != null) {
                    put("answer", kotlinx.serialization.json.JsonPrimitive(r.synthesizedAnswer))
                    put("totalMs", kotlinx.serialization.json.JsonPrimitive(r.totalMs))
                    put("timings", kotlinx.serialization.json.JsonObject(r.stageTimings.associate { it.first to kotlinx.serialization.json.JsonPrimitive(it.second) }))
                    put("rejected", kotlinx.serialization.json.JsonPrimitive(r.rejectedClaimCount))
                    put("sources", kotlinx.serialization.json.JsonPrimitive(r.totalSourcesScraped))
                    put("chunks", kotlinx.serialization.json.JsonPrimitive(r.totalChunksIndexed))
                    put("unverifiedNumbers", kotlinx.serialization.json.JsonArray(r.unverifiedNumbers.map { kotlinx.serialization.json.JsonPrimitive(it.text) }))
                    put("claims", kotlinx.serialization.json.JsonArray(r.verifiedClaims.map { c ->
                        kotlinx.serialization.json.buildJsonObject {
                            put("i", kotlinx.serialization.json.JsonPrimitive(c.citationIndex))
                            put("claim", kotlinx.serialization.json.JsonPrimitive(c.claim))
                            put("quote", kotlinx.serialization.json.JsonPrimitive(c.exactQuote))
                            put("url", kotlinx.serialization.json.JsonPrimitive(c.chunk.url))
                            put("trust", kotlinx.serialization.json.JsonPrimitive(c.trustLevel.name))
                            put("title", kotlinx.serialization.json.JsonPrimitive(c.chunk.title))
                            put("page", kotlinx.serialization.json.JsonPrimitive(c.chunk.page))
                            put("meta", kotlinx.serialization.json.JsonPrimitive(c.chunk.meta.toString()))
                        }
                    }))
                    put("usedDomains", kotlinx.serialization.json.JsonArray(r.usedChunks.map { it.chunk.domain }.distinct().map { kotlinx.serialization.json.JsonPrimitive(it) }))
                }
            }
            // Testlauf: alle Exportformate im eingestellten Zitierstil daneben ablegen
            if (r != null) {
                val style = settingsStore.current.citationStyle
                for (f in com.veritas.localresearch.export.ExportFormat.entries) {
                    runCatching {
                        val bytes = withContext(Dispatchers.Default) { f.render(getApplication(), r, style) }
                        File(dir, "$safeTag.${f.extension}").writeBytes(bytes)
                    }.onFailure { android.util.Log.e("VeritasExport", "${f.name}: $it", it) }
                }
            }
            out.writeText(json.toString())
        }
    }

    /** Schreibt den aktuellen Bericht im eingestellten Zitierstil in die vom Nutzer gewaehlte Datei. */
    fun exportReport(uri: Uri, format: com.veritas.localresearch.export.ExportFormat) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            restored.await()
            var writeStarted = false
            val result = runCatching {
                val report = _uiState.value.report ?: error(tr("export_no_report"))
                val bytes = withContext(Dispatchers.Default) { format.render(app, report, settingsStore.current.citationStyle) }
                if (bytes.isEmpty()) error("0 Bytes")
                withContext(Dispatchers.IO) {
                    val out = runCatching { app.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
                        ?: app.contentResolver.openOutputStream(uri, "w") ?: error(tr("file_unwritable"))
                    writeStarted = true
                    out.use { it.write(bytes); it.flush() }
                }
            }
            result.onSuccess {
                android.widget.Toast.makeText(app, tr("saved", format.label), android.widget.Toast.LENGTH_SHORT).show()
            }.onFailure { e ->
                android.util.Log.e("VeritasExport", "Export ${format.name}", e)
                // Zieldatei NUR loeschen, wenn ein Schreibvorgang bereits begonnen hat (nicht bei Render-Fehler auf bestehender Datei!)
                if (writeStarted) {
                    withContext(Dispatchers.IO) { runCatching { android.provider.DocumentsContract.deleteDocument(app.contentResolver, uri) } }
                }
                _uiState.update { it.copy(errorMessage = tr("err_export", e.message)) }
            }
        }
    }

    /** [keepResume]: Journal behalten, damit der Lauf beim naechsten Start weitergeht (Zeitgrenze von Android). */
    fun stopResearch(keepResume: Boolean = false) {
        if (!keepResume) activeJournal?.discard()
        val wasResearchRunning = activeResearchJob?.isActive == true || _uiState.value.progress.isRunning
        planAnswer?.complete(null)
        generator.cancelGeneration()
        activeResearchJob?.cancel()
        val importing = importJob?.isActive == true
        importJob?.cancel()
        _uiState.update {
            it.copy(
                importStatus = if (importing) null else it.importStatus,
                importBatch = if (importing) null else it.importBatch,
                streamingDraft = "",
                progress = if (wasResearchRunning) it.progress.copy(isRunning = false, stageTitle = tr("stopped")) else it.progress
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        generator.cancelGeneration()
        activeResearchJob?.cancel()
        importJob?.cancel()
        llamaEngine.close()
        onnxEmbedder.close()
        reranker.close()
        webScraper.destroy()
        ftsStore.close()
        runCatching { sharedHttpClient.dispatcher.executorService.shutdown() }
        runCatching { sharedHttpClient.connectionPool.evictAll() }
    }
}
