package io.agedm.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.agedm.tv.AgeTvApplication
import io.agedm.tv.data.AgeRoute
import io.agedm.tv.data.AgeRelatedItem
import io.agedm.tv.data.AnimeCard
import io.agedm.tv.data.episodeIndexOrFirst
import io.agedm.tv.data.AnimeDetail
import io.agedm.tv.data.BangumiCollectionStatus
import io.agedm.tv.data.BangumiComment
import io.agedm.tv.data.BangumiMetadata
import io.agedm.tv.data.EpisodeDownloadSelection
import io.agedm.tv.data.EpisodeItem
import io.agedm.tv.data.EpisodeSource
import io.agedm.tv.data.SUPPLEMENTAL_PROVIDER_IDS
import io.agedm.tv.data.isAgeSource
import io.agedm.tv.data.loadedSupplementalProviders
import io.agedm.tv.data.mergeDistinctSources
import io.agedm.tv.data.orderedByPriority
import io.agedm.tv.data.replaceSourcesForProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import io.agedm.tv.databinding.ActivityDetailBinding
import io.agedm.tv.ui.adapter.EpisodeAdapter
import io.agedm.tv.ui.adapter.PosterCardAdapter
import io.agedm.tv.ui.adapter.SourceAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class DetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDetailBinding
    private lateinit var sourceAdapter: SourceAdapter
    private lateinit var episodeAdapter: EpisodeAdapter
    private lateinit var relatedAdapter: PosterCardAdapter
    private lateinit var similarAdapter: PosterCardAdapter
    private lateinit var bangumiSimilarAdapter: PosterCardAdapter

    private val app: AgeTvApplication
        get() = application as AgeTvApplication

    private val downloadSelection = EpisodeDownloadSelection()
    private var detail: AnimeDetail? = null
    private val availabilityDetail = MutableStateFlow<AnimeDetail?>(null)
    private var selectedSourceIndex: Int = 0
    private var selectedEpisodeIndex: Int = 0
    private var previewSourceIndex: Int = 0
    private var previewEpisodeIndex: Int = 0
    private var renderedEpisodeSourceKey: String? = null
    private var supplementalSourceLoading = false
    private var sourceRefreshLoading = false
    private var lastSourceRefreshMs = 0L
    private var episodesDescending = false
    private var sourceMatchDialogLoading = false
    private var bangumiCollectionStatus: BangumiCollectionStatus? = null
    private var bangumiCollectionLoading = false
    private var airingWeekdays: List<Int> = emptyList()
    private var weeklyScheduleJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        savedInstanceState?.getString("download_source")?.let {
            downloadSelection.begin(it)
            downloadSelection.selectAll(savedInstanceState.getIntArray("download_indices")?.toList().orEmpty())
        }
        setupLists()
        setupButtons()
        setupBackBehavior()
        collectIncomingRoutes()
        collectBangumiMetadataUpdates()
        loadDetail()
        val id = intent.getLongExtra(EXTRA_ANIME_ID, 0L)
        if (id > 0 && !isFinishing) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    availabilityDetail.collectLatest { onlineDetail ->
                        binding.availabilityBadge.isVisible = false
                        val checks = app.ageRepository.posterAvailability
                        val result = if (onlineDetail == null) checks.cached(id) else checks.check(onlineDetail)
                        binding.availabilityBadge.showFirstEpisodeCheck(result)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.linkCastManager.consumePendingRoute()?.let(::handleIncomingRoute)
        detail?.let { loaded ->
            bindUpdateInfo(loaded)
            refreshWeeklySchedule(loaded)
            refreshBangumiCollectionState(loaded)
            val record = app.playbackStore.getRecord(loaded.animeId)
            binding.playButton.text = record?.let { "继续 ${it.episodeLabel}" } ?: "立即播放"
            if (android.os.SystemClock.elapsedRealtime() - lastSourceRefreshMs > 5 * 60_000L) {
                refreshSources(silent = true)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("download_source", downloadSelection.sourceKey)
        outState.putIntArray("download_indices", downloadSelection.indices.toIntArray())
    }

    private fun setupLists() {
        sourceAdapter = SourceAdapter(
            onSelected = ::onSourceSelected,
            onFocused = ::onSourceFocused,
            onAction = ::onLoadSupplementalSources,
        )
        episodeAdapter = EpisodeAdapter(::onEpisodeSelected, ::onEpisodeLongSelected)
        relatedAdapter = PosterCardAdapter { openDetail(it.animeId) }
        similarAdapter = PosterCardAdapter { openDetail(it.animeId) }
        bangumiSimilarAdapter = PosterCardAdapter { openDetail(it.animeId) }

        binding.sourceRecycler.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.sourceRecycler.adapter = sourceAdapter
        binding.sourceRecycler.itemAnimator = null

        binding.episodeRecycler.layoutManager = GridLayoutManager(this, 4)
        binding.episodeRecycler.adapter = episodeAdapter
        binding.episodeRecycler.itemAnimator = null

        binding.relatedRecycler.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.relatedRecycler.adapter = relatedAdapter
        binding.relatedRecycler.itemAnimator = null

        binding.similarRecycler.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.similarRecycler.adapter = similarAdapter
        binding.similarRecycler.itemAnimator = null

        binding.bangumiSimilarRecycler.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.bangumiSimilarRecycler.adapter = bangumiSimilarAdapter
        binding.bangumiSimilarRecycler.itemAnimator = null
    }

    private fun setupButtons() {
        binding.backButton.setOnClickListener { finish() }
        binding.homeButton.setOnClickListener {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            finish()
        }
        binding.playButton.setOnClickListener {
            val loadedDetail = detail ?: return@setOnClickListener
            val record = app.playbackStore.getRecord(loadedDetail.animeId)
            if (record != null) {
                launchPlayer(
                    sourceIndex = selectedSourceIndexFor(record.sourceKey),
                    episodeIndex = record.episodeIndex,
                    preferredSourceKey = record.sourceKey,
                    resumePositionMs = record.positionMs,
                    preferResumePrompt = false,
                )
            } else {
                val source = loadedDetail.sources.getOrNull(selectedSourceIndex) ?: return@setOnClickListener
                val episode = source.episodes.firstOrNull { it.index == selectedEpisodeIndex } ?: return@setOnClickListener
                launchPlayer(
                    sourceIndex = selectedSourceIndex,
                    episodeIndex = episode.index,
                    preferredSourceKey = source.key,
                )
            }
        }
        binding.downloadEpisodesButton.setOnClickListener { beginDownloadSelection() }
        binding.downloadAllButton.setOnClickListener {
            val source = detail?.sources?.getOrNull(previewSourceIndex) ?: return@setOnClickListener
            enqueueEpisodes(source, source.episodes)
        }
        binding.downloadSelectedButton.setOnClickListener {
            val source = detail?.sources?.getOrNull(previewSourceIndex) ?: return@setOnClickListener
            if (downloadSelection.sourceKey != source.key) return@setOnClickListener
            enqueueEpisodes(source, source.episodes.filter { it.index in downloadSelection.indices })
        }
        binding.selectAllEpisodesButton.setOnClickListener {
            val source = detail?.sources?.getOrNull(previewSourceIndex) ?: return@setOnClickListener
            downloadSelection.selectAll(source.episodes.map { it.index })
            renderDownloadSelection()
        }
        binding.cancelDownloadSelectionButton.setOnClickListener { exitDownloadSelection() }
        binding.downloadManagerButton.setOnClickListener {
            startActivity(MainActivity.createDownloadsIntent(this))
        }
        binding.refreshSourcesButton.setOnClickListener { refreshSources() }
        binding.latestEpisodeButton.isVisible = true
        binding.latestEpisodeButton.text = "播放最新集"
        binding.latestEpisodeButton.setOnClickListener {
            val source = detail?.sources?.getOrNull(previewSourceIndex) ?: return@setOnClickListener
            val latest = source.episodes.lastOrNull() ?: return@setOnClickListener
            launchPlayer(previewSourceIndex, latest.index, preferredSourceKey = source.key, playLatest = true)
        }
        binding.episodeOrderButton.setOnClickListener {
            episodesDescending = !episodesDescending
            getPreferences(Context.MODE_PRIVATE).edit().putBoolean("episodes_descending", episodesDescending).apply()
            binding.episodeOrderButton.text = if (episodesDescending) "倒序 · 最新在前" else "正序 · 最早在前"
            detail?.sources?.getOrNull(previewSourceIndex)?.let {
                episodeAdapter.submitList(if (episodesDescending) it.episodes.reversed() else it.episodes, previewEpisodeIndex, it.key)
                binding.episodeRecycler.scrollToPosition(0)
            }
        }
        episodesDescending = getPreferences(Context.MODE_PRIVATE).getBoolean("episodes_descending", false)
        binding.episodeOrderButton.text = if (episodesDescending) "倒序 · 最新在前" else "正序 · 最早在前"
        binding.bangumiWishButton.setOnClickListener { selectBangumiCollectionStatus(BangumiCollectionStatus.WISH) }
        binding.bangumiDoingButton.setOnClickListener { selectBangumiCollectionStatus(BangumiCollectionStatus.DO) }
        binding.bangumiCollectButton.setOnClickListener { selectBangumiCollectionStatus(BangumiCollectionStatus.COLLECT) }
        binding.bangumiOnHoldButton.setOnClickListener { selectBangumiCollectionStatus(BangumiCollectionStatus.ON_HOLD) }
        binding.bangumiDroppedButton.setOnClickListener { selectBangumiCollectionStatus(BangumiCollectionStatus.DROPPED) }
    }

    private fun beginDownloadSelection(initial: EpisodeItem? = null) {
        val source = detail?.sources?.getOrNull(previewSourceIndex) ?: return
        if (source.episodes.isEmpty()) return
        downloadSelection.begin(source.key, initial?.index)
        renderDownloadSelection()
        if (initial == null) {
            binding.episodeRecycler.post {
                val position = if (episodesDescending) 0 else episodeAdapter.selectedPosition().coerceAtLeast(0)
                binding.episodeRecycler.scrollToPosition(position)
                binding.episodeRecycler.post {
                    binding.episodeRecycler.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus()
                }
            }
        }
    }

    private fun onEpisodeLongSelected(episode: EpisodeItem) {
        if (!downloadSelection.active) beginDownloadSelection(episode) else {
            val source = detail?.sources?.getOrNull(previewSourceIndex) ?: return
            val count = downloadSelection.indices.size
            val actions = mutableListOf<Pair<String, () -> Unit>>()
            if (count > 0) actions += "下载所选 $count 集" to {
                enqueueEpisodes(source, source.episodes.filter { it.index in downloadSelection.indices })
            }
            actions += "全选 ${source.episodes.size} 集" to {
                downloadSelection.selectAll(source.episodes.map { it.index }); renderDownloadSelection()
            }
            actions += "退出多选" to { exitDownloadSelection() }
            MaterialAlertDialogBuilder(this).setTitle("已选 $count 集")
                .setItems(actions.map { it.first }.toTypedArray()) { _, index -> actions[index].second() }.show()
        }
    }

    private fun renderDownloadSelection() {
        binding.downloadSelectionBar.isVisible = downloadSelection.active
        binding.episodeSelectionHint.text = if (downloadSelection.active) {
            "已选 ${downloadSelection.indices.size} 集 · OK 勾选，长按下载操作，返回退出"
        } else "长按任一集可多选下载 · OK 播放"
        binding.downloadSelectedButton.text = "下载所选（${downloadSelection.indices.size}）"
        binding.downloadSelectedButton.isEnabled = downloadSelection.indices.isNotEmpty()
        episodeAdapter.setMultiSelection(downloadSelection.indices.takeIf { downloadSelection.active })
    }

    private fun exitDownloadSelection() {
        downloadSelection.clear()
        renderDownloadSelection()
        binding.episodeRecycler.findFocus()?.requestFocus() ?: binding.downloadEpisodesButton.requestFocus()
    }

    private fun enqueueEpisodes(source: EpisodeSource, episodes: List<EpisodeItem>) {
        val loaded = detail ?: return
        if (episodes.isEmpty()) return
        try {
            val added = app.offlineDownloads.queueEpisodes(loaded, source, episodes)
            binding.downloadStatusText.isVisible = true
            binding.downloadStatusText.text = if (added == 0) "所选剧集已在下载队列中" else {
                "已加入 $added 集 · 后台下载，可在下载分区查看"
            }
            if (downloadSelection.active) exitDownloadSelection()
        } catch (error: Exception) {
            binding.downloadStatusText.isVisible = true
            binding.downloadStatusText.text = "加入下载失败：${error.message.orEmpty()}"
        }
    }

    private fun setupBackBehavior() {
        onBackPressedDispatcher.addCallback(this) {
            if (downloadSelection.active) exitDownloadSelection() else finish()
        }
    }

    private fun collectIncomingRoutes() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                app.linkCastManager.incomingRoutes.collectLatest {
                    val route = app.linkCastManager.consumePendingRoute() ?: return@collectLatest
                    handleIncomingRoute(route)
                }
            }
        }
    }

    private fun collectBangumiMetadataUpdates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.ageRepository.bangumiMetadataUpdates.collectLatest { (animeId, metadata) ->
                    val currentDetail = detail?.takeIf { it.animeId == animeId } ?: return@collectLatest
                    detail = currentDetail.copy(bangumi = metadata)
                    bindBangumiPanel(metadata)
                }
            }
        }
    }

    private fun loadDetail() {
        val animeId = intent.getLongExtra(EXTRA_ANIME_ID, 0L)
        if (app.hiddenLibrary.contains(animeId) && !intent.getBooleanExtra(EXTRA_FROM_LIBRARY, false)) {
            finish()
            return
        }
        if (animeId <= 0L) {
            showError("无效的动画 ID")
            return
        }
        sourceRefreshLoading = true
        lifecycleScope.launch {
            var showingCached = false
            val cached = app.offlineDownloads.playbackDetail(animeId, app.ageRepository.peekDetail(animeId))
            if (cached != null) {
                val ordered = cached.copy(
                    sources = cached.sources.orderedByPriority(app.playbackStore.getSourcePriority()),
                )
                detail = ordered
                bindDetail(ordered, requestFocus = true)
                showingCached = true
            } else {
                binding.loadingLayout.isVisible = true
                binding.errorText.isVisible = false
                binding.detailScrollView.isVisible = false
            }
            runCatching { app.ageRepository.fetchDetail(animeId, forceRefresh = true) }
                .onSuccess { loadedDetail ->
                    val orderedDetail = loadedDetail.copy(
                        sources = loadedDetail.sources.orderedByPriority(app.playbackStore.getSourcePriority()),
                    )
                    val previousSourceKey = detail?.sources?.getOrNull(previewSourceIndex)?.key
                    val previousEpisodeIndex = previewEpisodeIndex.takeIf { showingCached }
                    detail = orderedDetail
                    availabilityDetail.value = orderedDetail
                    lastSourceRefreshMs = android.os.SystemClock.elapsedRealtime()
                    bindDetail(
                        orderedDetail,
                        requestFocus = !showingCached,
                        preferredSourceKey = previousSourceKey,
                        preferredEpisodeIndex = previousEpisodeIndex,
                    )
                }
                .onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    if (!showingCached) {
                        showError("详情加载失败：${error.message.orEmpty()}")
                    } else {
                        Toast.makeText(this@DetailActivity, "刷新失败，暂时显示缓存，可重试刷新源", Toast.LENGTH_SHORT).show()
                    }
                }
            sourceRefreshLoading = false
            updateRefreshSourcesButton()
        }
    }

    private fun bindDetail(
        loadedDetail: AnimeDetail,
        requestFocus: Boolean = false,
        preferredSourceKey: String? = null,
        preferredEpisodeIndex: Int? = null,
    ) {
        binding.loadingLayout.isVisible = false
        binding.errorText.isVisible = false
        binding.detailScrollView.isVisible = true

        binding.pageTitle.text = loadedDetail.title
        binding.titleText.text = loadedDetail.title
        bindUpdateInfo(loadedDetail)
        refreshWeeklySchedule(loadedDetail)
        buildTagPills(binding.tagsContainer, loadedDetail.tags.split(" ").filter { it.isNotBlank() })
        binding.introText.text = htmlToPlainText(loadedDetail.introHtml).ifBlank { "暂无简介" }
        binding.coverImage.loadPosterImage(loadedDetail.cover)
        bindBangumiPanel(loadedDetail.bangumi)
        app.ageRepository.prefetchBangumiMetadata(
            animeId = loadedDetail.animeId,
            title = loadedDetail.title,
        )
        bangumiCollectionStatus = app.bangumiAccountService.cachedCollectionStatus(loadedDetail.animeId)
        bangumiCollectionLoading = false
        renderBangumiCollectionState()
        refreshBangumiCollectionState(loadedDetail)

        val record = app.playbackStore.getRecord(loadedDetail.animeId)
        val resolvedSourceKey = preferredSourceKey ?: downloadSelection.sourceKey ?: record?.sourceKey ?: loadedDetail.sources.firstOrNull()?.key
        selectedSourceIndex = resolveSourceIndex(loadedDetail, resolvedSourceKey)
        val selectedSource = loadedDetail.sources.getOrNull(selectedSourceIndex)
        selectedEpisodeIndex = resolveEpisodeIndex(selectedSource, preferredEpisodeIndex)
        previewSourceIndex = selectedSourceIndex
        previewEpisodeIndex = selectedEpisodeIndex
        bindSelectionPanels(
            preferredSourceKey = loadedDetail.sources.getOrNull(selectedSourceIndex)?.key,
            previewSourceKey = loadedDetail.sources.getOrNull(previewSourceIndex)?.key,
        )

        relatedAdapter.submitList(loadedDetail.related.filterNot { app.hiddenLibrary.contains(it.animeId) }.map(::toCard))
        similarAdapter.submitList(loadedDetail.similar.filterNot { app.hiddenLibrary.contains(it.animeId) }.map(::toCard))
        binding.relatedTitle.isVisible = relatedAdapter.itemCount > 0
        binding.relatedRecycler.isVisible = relatedAdapter.itemCount > 0
        binding.similarTitle.isVisible = similarAdapter.itemCount > 0
        binding.similarRecycler.isVisible = similarAdapter.itemCount > 0

        binding.playButton.text = record?.let { "继续 ${it.episodeLabel}" }
            ?: getString(io.agedm.tv.R.string.btn_play_now)
        updateRefreshSourcesButton()
        if (requestFocus) {
            binding.playButton.requestFocus()
        }
    }

    private fun bindUpdateInfo(loadedDetail: AnimeDetail) {
        binding.metaText.text = detailStatusText(loadedDetail.status, loadedDetail.updateLabel)
        val scheduleText = animeWeeklyScheduleText(loadedDetail.status, airingWeekdays)
        binding.weeklyScheduleText.text = scheduleText
        binding.weeklyScheduleText.isVisible = scheduleText != null
        val updateText = animeUpdateText(loadedDetail.lastUpdatedEpochMs)
        binding.lastUpdateText.text = updateText
        binding.lastUpdateText.isVisible = updateText != null
    }

    private fun refreshWeeklySchedule(loadedDetail: AnimeDetail, forceRefresh: Boolean = false) {
        if (loadedDetail.status.trim() != "连载" || weeklyScheduleJob?.isActive == true) return
        weeklyScheduleJob = lifecycleScope.launch {
            val days = try {
                app.ageRepository.fetchAiringWeekdays(loadedDetail.animeId, forceRefresh)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                emptyList<Int>()
            }
            val current = detail?.takeIf { it.animeId == loadedDetail.animeId } ?: return@launch
            airingWeekdays = days
            bindUpdateInfo(current)
        }
    }

    private fun refreshBangumiCollectionState(loadedDetail: AnimeDetail) {
        if (app.hiddenLibrary.contains(loadedDetail.animeId) || !app.bangumiAccountService.isLoggedIn()) {
            bangumiCollectionLoading = false
            renderBangumiCollectionState()
            return
        }
        bangumiCollectionLoading = true
        renderBangumiCollectionState()
        lifecycleScope.launch {
            val status = runCatching {
                app.bangumiAccountService.fetchCollectionStatus(loadedDetail.animeId, loadedDetail.title)
            }.getOrNull()
            if (detail?.animeId != loadedDetail.animeId) return@launch
            bangumiCollectionLoading = false
            if (status != null) {
                bangumiCollectionStatus = status
            }
            renderBangumiCollectionState()
        }
    }

    private fun selectBangumiCollectionStatus(status: BangumiCollectionStatus) {
        val loadedDetail = detail ?: return
        if (!app.bangumiAccountService.isLoggedIn()) {
            Toast.makeText(this, "请先在设置中登录 Bangumi 账号", Toast.LENGTH_SHORT).show()
            return
        }
        bangumiCollectionStatus = status
        renderBangumiCollectionState()
        app.bangumiAccountService.enqueueManualStatusUpdate(
            animeId = loadedDetail.animeId,
            title = loadedDetail.title,
            status = status,
        )
        Toast.makeText(this, "已加入 Bangumi 同步队列：${status.label}", Toast.LENGTH_SHORT).show()
    }

    private fun renderBangumiCollectionState() {
        val visible = detail?.let { !app.hiddenLibrary.contains(it.animeId) } == true
        binding.bangumiCollectionActions.isVisible = visible
        binding.bangumiCollectionHintText.isVisible = visible
        if (!visible) return
        val current = bangumiCollectionStatus
        val account = app.bangumiAccountService.currentAccount()
        renderBangumiStatusButton(binding.bangumiWishButton, BangumiCollectionStatus.WISH, current)
        renderBangumiStatusButton(binding.bangumiDoingButton, BangumiCollectionStatus.DO, current)
        renderBangumiStatusButton(binding.bangumiCollectButton, BangumiCollectionStatus.COLLECT, current)
        renderBangumiStatusButton(binding.bangumiOnHoldButton, BangumiCollectionStatus.ON_HOLD, current)
        renderBangumiStatusButton(binding.bangumiDroppedButton, BangumiCollectionStatus.DROPPED, current)
        binding.bangumiCollectionHintText.text = when {
            account == null -> "登录 Bangumi 后可同步 想看 / 在看 / 看过 / 搁置 / 抛弃"
            bangumiCollectionLoading -> "正在读取 Bangumi 收藏状态..."
            current != null -> "Bangumi 当前状态：${current.label}"
            else -> "Bangumi 当前还没有这部动画的收藏记录"
        }
    }

    private fun renderBangumiStatusButton(
        button: android.widget.Button,
        status: BangumiCollectionStatus,
        current: BangumiCollectionStatus?,
    ) {
        button.text = if (current == status) "✓ ${status.label}" else status.label
    }

    private fun bindSelectionPanels(
        preferredSourceKey: String? = null,
        focusSourceKey: String? = null,
        previewSourceKey: String? = null,
        animatePreview: Boolean = false,
    ) {
        val loadedDetail = detail ?: return
        binding.pageSubtitle.text = "共 ${loadedDetail.sources.sumOf { it.episodes.size }} 个可选分集"

        selectedSourceIndex = resolveSourceIndex(loadedDetail, preferredSourceKey)
        val selectedSource = loadedDetail.sources.getOrNull(selectedSourceIndex)
        if (selectedSource == null) {
            sourceAdapter.submitList(emptyList(), null, sourceActionLabel(loadedDetail))
            episodeAdapter.submitList(emptyList(), 0)
            return
        }

        selectedEpisodeIndex = resolveEpisodeIndex(selectedSource, selectedEpisodeIndex)
        sourceAdapter.submitList(loadedDetail.sources, selectedSource.key, sourceActionLabel(loadedDetail))
        if (!binding.sourceRecycler.hasFocus()) binding.sourceRecycler.scrollToPosition(selectedSourceIndex)

        val previousPreviewIndex = previewSourceIndex
        previewSourceIndex = resolveSourceIndex(loadedDetail, previewSourceKey ?: selectedSource.key)
        val previewSource = loadedDetail.sources.getOrNull(previewSourceIndex) ?: selectedSource
        previewEpisodeIndex = if (previewSource.key == selectedSource.key) {
            selectedEpisodeIndex
        } else {
            resolveEpisodeIndex(previewSource, previewEpisodeIndex)
        }
        renderEpisodePreview(
            source = previewSource,
            animate = animatePreview,
            direction = previewSourceIndex.compareTo(previousPreviewIndex).takeIf { it != 0 } ?: 1,
        )

        focusSourceKey?.let(::focusSourceKey)
    }

    private fun resolveSourceIndex(loadedDetail: AnimeDetail, preferredSourceKey: String?): Int {
        return preferredSourceKey
            ?.let { sourceKey ->
                loadedDetail.sources.indexOfFirst { it.key == sourceKey }
                    .takeIf { it >= 0 }
            }
            ?: selectedSourceIndex.coerceIn(0, loadedDetail.sources.lastIndex.coerceAtLeast(0))
    }

    private fun resolveEpisodeIndex(source: EpisodeSource?, preferredEpisodeIndex: Int? = null): Int {
        if (source == null || source.episodes.isEmpty()) return 0
        preferredEpisodeIndex?.let { index ->
            return source.episodeIndexOrFirst(index)
        }
        val record = detail?.animeId?.let(app.playbackStore::getRecord)
        if (record != null && record.sourceKey == source.key) {
            return source.episodeIndexOrFirst(record.episodeIndex)
        }
        return source.episodeIndexOrFirst(0)
    }

    private fun renderEpisodePreview(
        source: EpisodeSource,
        animate: Boolean,
        direction: Int,
    ) {
        downloadSelection.reconcile(source.key, source.episodes.mapTo(mutableSetOf()) { it.index })
        renderDownloadSelection()
        // Apply the new source immediately. An old animation must never replace newer content.
        binding.episodeRecycler.animate().cancel()
        val sourceChanged = renderedEpisodeSourceKey != source.key
        episodeAdapter.submitList(
            if (episodesDescending) source.episodes.reversed() else source.episodes,
            previewEpisodeIndex,
            source.key,
        )
        renderedEpisodeSourceKey = source.key
        if (sourceChanged) {
            binding.episodeRecycler.scrollToPosition(if (episodesDescending) 0 else episodeAdapter.selectedPosition().coerceAtLeast(0))
        }
        binding.episodeRecycler.translationX = 0f
        binding.episodeRecycler.alpha = 1f
        if (animate && binding.episodeRecycler.isLaidOut && !binding.episodeRecycler.hasFocus()) {
            binding.episodeRecycler.translationX = if (direction >= 0) 44f else -44f
            binding.episodeRecycler.alpha = 0.6f
            binding.episodeRecycler.animate().translationX(0f).alpha(1f).setDuration(180L).start()
        }
    }

    private fun sourceActionLabel(loadedDetail: AnimeDetail): String? {
        val missingProviders = SUPPLEMENTAL_PROVIDER_IDS - loadedDetail.sources.loadedSupplementalProviders()
        if (missingProviders.isEmpty()) return null
        if (supplementalSourceLoading) return "正在加载其他源..."
        return if (loadedDetail.sources.loadedSupplementalProviders().isEmpty()) "加载其他源" else "继续加载其他源"
    }

    private fun onLoadSupplementalSources() {
        if (supplementalSourceLoading || sourceRefreshLoading) return
        val loadedDetail = detail ?: return
        val requestFocus = currentFocus
        supplementalSourceLoading = true
        bindSelectionPanels(
            preferredSourceKey = loadedDetail.sources.getOrNull(selectedSourceIndex)?.key,
            previewSourceKey = loadedDetail.sources.getOrNull(previewSourceIndex)?.key,
        )

        lifecycleScope.launch {
            runCatching {
                app.ageRepository.fetchSupplementalSources(
                    animeId = loadedDetail.animeId,
                    title = loadedDetail.title,
                )
            }.onSuccess { extraSources ->
                supplementalSourceLoading = false
                val currentDetail = detail?.takeIf { it.animeId == loadedDetail.animeId } ?: return@launch
                val existingKeys = currentDetail.sources.mapTo(linkedSetOf()) { it.key }
                val mergedSources = currentDetail.sources
                    .mergeDistinctSources(extraSources)
                    .orderedByPriority(app.playbackStore.getSourcePriority())
                detail = currentDetail.copy(sources = mergedSources)

                val firstNewKey = mergedSources.firstOrNull { it.key !in existingKeys }?.key
                if (firstNewKey != null && currentFocus === requestFocus && hasWindowFocus()) {
                    selectedSourceIndex = mergedSources.indexOfFirst { it.key == firstNewKey }.coerceAtLeast(0)
                    selectedEpisodeIndex = 0
                    bindSelectionPanels(preferredSourceKey = firstNewKey, focusSourceKey = firstNewKey)
                    Toast.makeText(this@DetailActivity, "已加载其他源", Toast.LENGTH_SHORT).show()
                } else {
                    bindSelectionPanels(
                        preferredSourceKey = currentDetail.sources.getOrNull(selectedSourceIndex)?.key,
                        previewSourceKey = currentDetail.sources.getOrNull(previewSourceIndex)?.key,
                    )
                    Toast.makeText(this@DetailActivity, if (firstNewKey != null) "已加载其他源" else "没有找到新的补充源", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { error ->
                supplementalSourceLoading = false
                bindSelectionPanels(preferredSourceKey = detail?.sources?.getOrNull(selectedSourceIndex)?.key)
                Toast.makeText(
                    this@DetailActivity,
                    "其他源加载失败：${error.message.orEmpty()}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun refreshSources(silent: Boolean = false) {
        if (sourceRefreshLoading || supplementalSourceLoading || sourceMatchDialogLoading) return
        val currentDetail = detail ?: return
        refreshWeeklySchedule(currentDetail, forceRefresh = !silent)
        sourceRefreshLoading = true
        updateRefreshSourcesButton()

        lifecycleScope.launch {
            runCatching {
                val refreshedDetail = app.ageRepository.fetchDetail(
                    animeId = currentDetail.animeId,
                    forceRefresh = true,
                )
                refreshedDetail.copy(
                    sources = refreshedDetail.sources.orderedByPriority(app.playbackStore.getSourcePriority()),
                )
            }.onSuccess { refreshedDetail ->
                // The user may have moved to another source while the request was in flight.
                val preferredSourceKey = detail?.sources?.getOrNull(previewSourceIndex)?.key
                val preferredEpisodeIndex = previewEpisodeIndex
                detail = refreshedDetail
                availabilityDetail.value = refreshedDetail
                lastSourceRefreshMs = android.os.SystemClock.elapsedRealtime()
                bindDetail(
                    loadedDetail = refreshedDetail,
                    requestFocus = false,
                    preferredSourceKey = preferredSourceKey,
                    preferredEpisodeIndex = preferredEpisodeIndex,
                )
                app.ageRepository.prefetchBangumiMetadata(
                    animeId = refreshedDetail.animeId,
                    title = refreshedDetail.title,
                    forceRefresh = true,
                )
                if (!silent) {
                    Toast.makeText(this@DetailActivity, "已刷新播放源", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                updateRefreshSourcesButton()
                Toast.makeText(
                    this@DetailActivity,
                    "刷新源失败：${error.message.orEmpty()}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            sourceRefreshLoading = false
            updateRefreshSourcesButton()
        }
    }

    private fun updateRefreshSourcesButton() {
        binding.refreshSourcesButton.text = getString(
            if (sourceRefreshLoading) io.agedm.tv.R.string.btn_refreshing_sources
            else io.agedm.tv.R.string.btn_refresh_sources,
        )
        // Keep the focused action attached and focusable while its request is running.
        // refreshSources already ignores duplicate activation.
        binding.refreshSourcesButton.isEnabled = true
        binding.latestEpisodeButton.isEnabled = detail?.sources?.getOrNull(previewSourceIndex)?.episodes?.isNotEmpty() == true
    }

    private fun focusSourceKey(sourceKey: String) {
        val position = detail?.sources?.indexOfFirst { it.key == sourceKey } ?: -1
        if (position < 0) return
        val origin = currentFocus
        binding.sourceRecycler.post outer@{
            if (currentFocus !== origin || !hasWindowFocus()) return@outer
            binding.sourceRecycler.scrollToPosition(position)
            binding.sourceRecycler.post inner@{
                if (currentFocus !== origin || !hasWindowFocus()) return@inner
                binding.sourceRecycler.findViewHolderForAdapterPosition(position)
                    ?.itemView
                    ?.requestFocus()
            }
        }
    }

    private fun onSourceFocused(source: EpisodeSource) {
        val loadedDetail = detail ?: return
        val index = loadedDetail.sources.indexOfFirst { it.key == source.key }
        if (index < 0 || index == previewSourceIndex) return

        val direction = index.compareTo(previewSourceIndex).takeIf { it != 0 } ?: 1
        previewSourceIndex = index
        updateRefreshSourcesButton()
        previewEpisodeIndex = if (index == selectedSourceIndex) {
            selectedEpisodeIndex
        } else {
            resolveEpisodeIndex(source)
        }
        renderEpisodePreview(source = source, animate = true, direction = direction)
    }

    private fun onSourceSelected(source: EpisodeSource) {
        val loadedDetail = detail ?: return
        val index = loadedDetail.sources.indexOfFirst { it.key == source.key }
        if (index < 0) return
        selectedSourceIndex = index
        selectedEpisodeIndex = if (previewSourceIndex == index) {
            source.episodeIndexOrFirst(previewEpisodeIndex)
        } else {
            resolveEpisodeIndex(source)
        }
        bindSelectionPanels(preferredSourceKey = source.key, previewSourceKey = source.key)

        if (!source.isAgeSource()) {
            showExternalMatchChooser(source)
        }
    }

    private fun onEpisodeSelected(episode: EpisodeItem) {
        if (downloadSelection.active) {
            downloadSelection.toggle(episode.index)
            renderDownloadSelection()
            return
        }
        val loadedDetail = detail ?: return
        val source = loadedDetail.sources.getOrNull(previewSourceIndex) ?: return
        selectedSourceIndex = previewSourceIndex
        selectedEpisodeIndex = episode.index
        previewEpisodeIndex = episode.index
        sourceAdapter.submitList(loadedDetail.sources, source.key, sourceActionLabel(loadedDetail))
        renderEpisodePreview(source = source, animate = false, direction = 1)
        launchPlayer(
            sourceIndex = previewSourceIndex,
            episodeIndex = episode.index,
            preferredSourceKey = source.key,
        )
    }

    private fun showExternalMatchChooser(source: EpisodeSource) {
        if (sourceMatchDialogLoading || sourceRefreshLoading) return
        val loadedDetail = detail ?: return
        sourceMatchDialogLoading = true
        Toast.makeText(this, "正在检索 ${source.providerName} 对应动画...", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            runCatching {
                app.ageRepository.searchSupplementalCandidates(
                    providerId = source.providerName,
                    title = loadedDetail.title,
                )
            }.onSuccess { rawCandidates ->
                sourceMatchDialogLoading = false
                val candidates = rawCandidates
                    .sortedByDescending { candidate -> if (candidate.title == source.matchTitle) 1 else 0 }
                if (candidates.isEmpty()) {
                    Toast.makeText(this@DetailActivity, "没有找到可更正的候选动画", Toast.LENGTH_SHORT).show()
                    return@onSuccess
                }

                val labels = candidates.map { candidate ->
                    if (candidate.title == source.matchTitle) "${candidate.title}（当前自动匹配）" else candidate.title
                }.toTypedArray()
                val checkedIndex = candidates.indexOfFirst { it.title == source.matchTitle }.coerceAtLeast(0)

                MaterialAlertDialogBuilder(this@DetailActivity)
                    .setTitle("选择 ${source.providerName} 对应动画")
                    .setSingleChoiceItems(labels, checkedIndex) { dialog, which ->
                        dialog.dismiss()
                        applyExternalMatchChoice(source, candidates[which])
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }.onFailure { error ->
                sourceMatchDialogLoading = false
                Toast.makeText(
                    this@DetailActivity,
                    "检索候选动画失败：${error.message.orEmpty()}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun applyExternalMatchChoice(source: EpisodeSource, candidate: io.agedm.tv.data.SupplementalCandidate) {
        val currentDetail = detail ?: return
        Toast.makeText(this, "正在切换到 ${candidate.title}", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            runCatching {
                app.ageRepository.fetchSupplementalSourcesForCandidate(
                    animeId = currentDetail.animeId,
                    candidate = candidate,
                )
            }.onSuccess { providerSources ->
                if (providerSources.isEmpty()) {
                    Toast.makeText(this@DetailActivity, "没有找到可用播放列表", Toast.LENGTH_SHORT).show()
                    return@onSuccess
                }
                val refreshedDetail = detail?.takeIf { it.animeId == currentDetail.animeId } ?: return@onSuccess
                val mergedSources = refreshedDetail.sources
                    .replaceSourcesForProvider(source.providerName, providerSources)
                    .orderedByPriority(app.playbackStore.getSourcePriority())
                detail = refreshedDetail.copy(sources = mergedSources)

                val targetKey = providerSources.first().key
                selectedSourceIndex = mergedSources.indexOfFirst { it.key == targetKey }.coerceAtLeast(0)
                selectedEpisodeIndex = 0
                previewSourceIndex = selectedSourceIndex
                previewEpisodeIndex = 0
                bindSelectionPanels(
                    preferredSourceKey = targetKey,
                    focusSourceKey = targetKey,
                    previewSourceKey = targetKey,
                )
                Toast.makeText(this@DetailActivity, "已切换到 ${candidate.title}", Toast.LENGTH_SHORT).show()
            }.onFailure { error ->
                Toast.makeText(
                    this@DetailActivity,
                    "切换匹配动画失败：${error.message.orEmpty()}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun selectedSourceIndexFor(sourceKey: String): Int {
        return detail?.sources?.indexOfFirst { it.key == sourceKey }?.takeIf { it >= 0 } ?: 0
    }

    private fun launchPlayer(
        sourceIndex: Int,
        episodeIndex: Int,
        preferredSourceKey: String? = null,
        resumePositionMs: Long = 0L,
        preferResumePrompt: Boolean = true,
        playLatest: Boolean = false,
    ) {
        val loadedDetail = detail ?: return
        startActivity(
            PlayerActivity.createIntent(
                context = this,
                animeId = loadedDetail.animeId,
                sourceIndex = sourceIndex + 1,
                episodeIndex = episodeIndex + 1,
                preferredSourceKey = preferredSourceKey,
                resumePositionMs = resumePositionMs,
                preferResumePrompt = preferResumePrompt,
                playLatest = playLatest,
            ).putExtra(EXTRA_FROM_LIBRARY, intent.getBooleanExtra(EXTRA_FROM_LIBRARY, false)),
        )
    }

    private fun openDetail(animeId: Long) {
        startActivity(createIntent(this, animeId))
    }

    private fun handleIncomingRoute(route: AgeRoute) {
        when (route) {
            AgeRoute.Home,
            is AgeRoute.Search,
            is AgeRoute.Web,
            -> {
                startActivity(
                    MainActivity.createIntent(this, route)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
                finish()
            }

            is AgeRoute.Detail -> {
                startActivity(createIntent(this, route.animeId))
                finish()
            }

            is AgeRoute.Play -> {
                startActivity(
                    PlayerActivity.createIntent(
                        context = this,
                        animeId = route.animeId,
                        sourceIndex = route.sourceIndex,
                        episodeIndex = route.episodeIndex,
                    ),
                )
                finish()
            }
        }
    }

    private fun showError(message: String) {
        binding.loadingLayout.isVisible = false
        binding.detailScrollView.isVisible = false
        binding.errorText.isVisible = true
        binding.errorText.text = message
    }

    private fun bindBangumiPanel(metadata: BangumiMetadata?) {
        if (metadata == null) {
            binding.bangumiPanel.isVisible = false
            binding.coverScoreGradient.isVisible = false
            binding.coverScoreText.isVisible = false
            return
        }

        binding.bangumiPanel.isVisible = true

        val score = metadata.score
        binding.coverScoreGradient.isVisible = score != null
        binding.coverScoreText.isVisible = score != null
        if (score != null) {
            binding.coverScoreText.text = metadata.scoreLabel.orEmpty()
        }

        if (metadata.ratingCounts.isNotEmpty()) {
            buildScoreDistBars(binding.bangumiScoreDistLayout, metadata.ratingCounts)
            binding.bangumiScoreDistLayout.isVisible = true
        } else {
            binding.bangumiScoreDistLayout.isVisible = false
        }

        val topTags = metadata.tags.sortedByDescending { it.count }.take(12).map { it.name }
        buildTagPills(binding.bangumiTagsContainer, topTags)

        binding.bangumiStaffText.text = metadata.staff
            .joinToString("\n") { role ->
                "${role.role} · ${role.names.joinToString("、")}"
            }
        binding.bangumiStaffText.isVisible = metadata.staff.isNotEmpty()

        bindBangumiComments(metadata.comments)
        bangumiSimilarAdapter.submitList(metadata.similar.filterNot { app.hiddenLibrary.contains(it.animeId) }.map(::toCard))
        binding.bangumiSimilarTitle.isVisible = bangumiSimilarAdapter.itemCount > 0
        binding.bangumiSimilarRecycler.isVisible = bangumiSimilarAdapter.itemCount > 0
    }

    private fun bindBangumiComments(comments: List<BangumiComment>) {
        binding.bangumiCommentsContainer.removeAllViews()
        binding.bangumiCommentsTitle.isVisible = comments.isNotEmpty()
        binding.bangumiCommentsContainer.isVisible = comments.isNotEmpty()
        comments.forEachIndexed { index, comment ->
            val view = TextView(this).apply {
                setBackgroundResource(io.agedm.tv.R.drawable.bg_panel_soft)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setTextColor(getColor(io.agedm.tv.R.color.age_text))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setLineSpacing(0f, 1.12f)
                text = buildCommentText(comment)
            }
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (index > 0) topMargin = dp(8)
            }
            binding.bangumiCommentsContainer.addView(view, params)
        }
    }

    private fun buildCommentText(comment: BangumiComment): String {
        val headline = buildList {
            add(comment.user)
            comment.state.takeIf { it.isNotBlank() }?.let(::add)
            comment.time.takeIf { it.isNotBlank() }?.let(::add)
            comment.score?.let { add("${it}分") }
        }.joinToString(" · ")
        return "$headline\n${comment.content}"
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density + 0.5f).toInt()
    }

    private fun buildTagPills(container: LinearLayout, tags: List<String>) {
        container.removeAllViews()
        tags.filter { it.isNotBlank() }.forEach { tag ->
            val pill = TextView(this).apply {
                text = tag
                setTextColor(getColor(io.agedm.tv.R.color.age_text))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setBackgroundResource(io.agedm.tv.R.drawable.bg_tag_pill)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                isFocusable = false
                isFocusableInTouchMode = false
            }
            container.addView(pill, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) })
        }
    }

    private fun buildScoreDistBars(container: LinearLayout, ratingCounts: Map<Int, Int>) {
        container.removeAllViews()
        if (ratingCounts.isEmpty()) return
        val maxCount = ratingCounts.values.maxOrNull() ?: return
        val accentColor = getColor(io.agedm.tv.R.color.age_focus)
        val trackColor = 0x1A355A77
        val textMuted = getColor(io.agedm.tv.R.color.age_text_muted)
        val barHeight = dp(6)

        (10 downTo 1).forEach { score ->
            val count = ratingCounts[score] ?: 0
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val label = TextView(this).apply {
                text = score.toString()
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                minWidth = dp(14)
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }
            val barLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val fillView = View(this).apply { setBackgroundColor(accentColor) }
            barLayout.addView(fillView, LinearLayout.LayoutParams(0, barHeight, count.toFloat()))
            val remaining = (maxCount - count).toFloat().coerceAtLeast(0f)
            if (remaining > 0f) {
                val trackView = View(this).apply { setBackgroundColor(trackColor) }
                barLayout.addView(trackView, LinearLayout.LayoutParams(0, barHeight, remaining))
            }
            val countLabel = TextView(this).apply {
                text = count.toString()
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                minWidth = dp(28)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
            }
            row.addView(label)
            row.addView(barLayout, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            })
            row.addView(countLabel)
            container.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { if (score < 10) topMargin = dp(2) })
        }
    }

    private fun toCard(item: AgeRelatedItem): AnimeCard {
        return AnimeCard(
            animeId = item.animeId,
            title = item.title,
            cover = item.cover,
            badge = item.updateLabel,
            subtitle = "相关作品",
            bgmScore = app.ageRepository.peekBangumiScore(item.animeId).orEmpty(),
        )
    }

    companion object {
        internal const val EXTRA_FROM_LIBRARY = "from_hidden_library"
        private const val EXTRA_ANIME_ID = "extra_anime_id"

        fun createIntent(context: Context, animeId: Long): Intent {
            return Intent(context, DetailActivity::class.java)
                .putExtra(EXTRA_ANIME_ID, animeId)
        }
    }
}
