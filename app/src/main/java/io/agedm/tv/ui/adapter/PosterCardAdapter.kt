package io.agedm.tv.ui.adapter

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Rect
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import io.agedm.tv.AgeTvApplication
import io.agedm.tv.R
import io.agedm.tv.data.AnimeCard
import io.agedm.tv.data.BangumiCollectionStatus
import io.agedm.tv.data.FirstEpisodeStatus
import io.agedm.tv.databinding.ItemPosterCardBinding
import io.agedm.tv.ui.MainActivity
import io.agedm.tv.ui.loadPosterImage
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class PosterCardAdapter(
    private val onSelected: (AnimeCard) -> Unit,
) : RecyclerView.Adapter<PosterCardAdapter.PosterViewHolder>() {

    private companion object {
        const val PAYLOAD_SELECTION = "payload_selection"
        const val PAYLOAD_SCORE = "payload_score"
        const val PAYLOAD_COLLECTION = "payload_collection"
        const val SCORE_PREFETCH_WORKER_COUNT = 2
    }

    var prefetchScores = true
        set(value) {
            if (value == field) return
            field = value
            if (!value) cancelScorePrefetch()
        }
    var onLongClick: ((AnimeCard) -> Unit)? = null
    var onSelectionToggle: ((AnimeCard) -> Unit)? = null
    var selectionMode: Boolean = false
        private set
    var selectedIds: Set<Long> = emptySet()
        private set

    private var items: List<AnimeCard> = emptyList()
    private val scoreCache = mutableMapOf<Long, String>()
    private val inFlightScoreIds = mutableSetOf<Long>()
    private val indexByAnimeId = mutableMapOf<Long, Int>()
    private val scorePrefetchLock = Any()
    private var scorePrefetchGeneration: Long = 0L
    private var scorePrefetchJobs: List<Job> = emptyList()
    private var attachedRecyclerView: RecyclerView? = null

    private val visibleRect = Rect()
    private var visibilityScheduled = false
    private val updateVisible = Runnable {
        visibilityScheduled = false
        val view = attachedRecyclerView ?: return@Runnable
        for (index in 0 until view.childCount) {
            val child = view.getChildAt(index)
            val holder = view.getChildViewHolder(child) as? PosterViewHolder ?: continue
            holder.updateProbe(child.isShown && child.getGlobalVisibleRect(visibleRect))
        }
    }
    private fun scheduleVisibilityCheck() {
        val view = attachedRecyclerView ?: return
        if (visibilityScheduled || !view.isAttachedToWindow) return
        visibilityScheduled = true
        view.postDelayed(updateVisible, 100)
    }

    private val onLayout = ViewTreeObserver.OnGlobalLayoutListener { scheduleVisibilityCheck() }
    private val onScroll = ViewTreeObserver.OnScrollChangedListener { scheduleVisibilityCheck() }
    private val windowListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            view.viewTreeObserver.addOnGlobalLayoutListener(onLayout)
            view.viewTreeObserver.addOnScrollChangedListener(onScroll)
            scheduleVisibilityCheck()
            restartScorePrefetch()
        }
        override fun onViewDetachedFromWindow(view: View) {
            if (view.viewTreeObserver.isAlive) {
                view.viewTreeObserver.removeOnGlobalLayoutListener(onLayout)
                view.viewTreeObserver.removeOnScrollChangedListener(onScroll)
            }
            view.removeCallbacks(updateVisible)
            visibilityScheduled = false
            val recycler = view as RecyclerView
            for (i in 0 until recycler.childCount) {
                (recycler.getChildViewHolder(recycler.getChildAt(i)) as? PosterViewHolder)?.updateProbe(false)
            }
            cancelScorePrefetch()
        }
    }

    init {
        setHasStableIds(true)
    }

    fun submitList(cards: List<AnimeCard>) {
        val deduplicated = cards.distinctBy { it.animeId }
        attachedRecyclerView?.retainFocusBeforeRemoval(deduplicated.mapTo(mutableSetOf()) { it.animeId })
        val diff = itemDiff(items, deduplicated, { a, b -> a.animeId == b.animeId })
        scoreCache.keys.retainAll(deduplicated.map { it.animeId }.toSet())
        items = deduplicated
        deduplicated.forEach { card ->
            if (card.bgmScore.isNotBlank()) {
                scoreCache[card.animeId] = card.bgmScore
            }
        }
        rebuildIndex()
        diff.dispatchUpdatesTo(this)
        restartScorePrefetch()
    }

    fun appendList(cards: List<AnimeCard>) {
        if (cards.isEmpty()) return
        val appended = cards.filter { it.animeId !in indexByAnimeId }
        if (appended.isEmpty()) return
        val start = items.size
        items = items + appended
        appended.forEach { card ->
            if (card.bgmScore.isNotBlank()) {
                scoreCache[card.animeId] = card.bgmScore
            }
        }
        rebuildIndex(start)
        notifyItemRangeInserted(start, appended.size)
        restartScorePrefetch()
    }

    fun updateSelectionState(
        selectionMode: Boolean,
        selectedIds: Set<Long>,
        changedAnimeIds: Collection<Long> = emptyList(),
    ) {
        this.selectionMode = selectionMode
        this.selectedIds = selectedIds
        if (changedAnimeIds.isNotEmpty()) {
            notifyAnimeIdsChanged(changedAnimeIds, PAYLOAD_SELECTION)
        }
    }

    fun refreshSelection(animeIds: Collection<Long>) {
        notifyAnimeIdsChanged(animeIds, PAYLOAD_SELECTION)
    }

    fun refreshCollectionStatuses(animeIds: Collection<Long>) {
        notifyAnimeIdsChanged(animeIds, PAYLOAD_COLLECTION)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PosterViewHolder {
        val binding = ItemPosterCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return PosterViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PosterViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun onBindViewHolder(holder: PosterViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            holder.bind(items[position])
            return
        }
        val item = items[position]
        val payloadSet = payloads.filterIsInstance<String>().toSet()
        var handled = false
        if (PAYLOAD_SELECTION in payloadSet) {
            holder.bindSelectionState(item)
            handled = true
        }
        if (PAYLOAD_SCORE in payloadSet) {
            holder.bindScore(item)
            handled = true
        }
        if (PAYLOAD_COLLECTION in payloadSet) {
            holder.bindCollectionStatus(item)
            handled = true
        }
        if (!handled) {
            holder.bind(item)
        }
    }

    override fun getItemViewType(position: Int): Int = R.layout.item_poster_card
    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long = items[position].animeId

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
        recyclerView.addOnAttachStateChangeListener(windowListener)
        if (recyclerView.isAttachedToWindow) windowListener.onViewAttachedToWindow(recyclerView)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        recyclerView.removeOnAttachStateChangeListener(windowListener)
        if (recyclerView.isAttachedToWindow) windowListener.onViewDetachedFromWindow(recyclerView)
        if (attachedRecyclerView === recyclerView) {
            attachedRecyclerView = null
        }
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun onViewAttachedToWindow(holder: PosterViewHolder) = scheduleVisibilityCheck()
    override fun onViewDetachedFromWindow(holder: PosterViewHolder) = holder.updateProbe(false)
    override fun onViewRecycled(holder: PosterViewHolder) = holder.updateProbe(false)

    inner class PosterViewHolder(
        private val binding: ItemPosterCardBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundItem: AnimeCard? = null
        private var probeJob: Job? = null
        private var probeFocused = false

        init {
            binding.cardRoot.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                if (selectionMode && onSelectionToggle != null) {
                    onSelectionToggle?.invoke(item)
                } else {
                    onSelected(item)
                }
            }
            binding.cardRoot.setOnLongClickListener {
                val item = boundItem ?: return@setOnLongClickListener false
                onLongClick?.let { handler ->
                    handler(item)
                    true
                } ?: false
            }
            binding.cardRoot.setOnFocusChangeListener { _, hasFocus ->
                scheduleVisibilityCheck()
                binding.titleText.setTextColor(if (hasFocus) Color.parseColor("#E8FFF7") else Color.WHITE)
            }
        }

        fun bind(item: AnimeCard) {
            if (boundItem?.animeId != item.animeId) updateProbe(false)
            boundItem = item
            scheduleVisibilityCheck()
            binding.posterImage.loadPosterImage(item.cover)
            binding.titleText.text = item.title
            binding.subtitleText.text = item.subtitle.ifBlank { item.description }
            binding.subtitleText.visibility =
                if (binding.subtitleText.text.isNullOrBlank()) View.GONE else View.VISIBLE
            binding.badgeText.text = item.badge
            binding.badgeGradient.visibility = if (item.badge.isBlank()) View.GONE else View.VISIBLE
            binding.badgeText.visibility =
                if (item.badge.isBlank()) View.GONE else View.VISIBLE
            bindScore(item)
            bindCollectionStatus(item)
            binding.cardRoot.tag = MainActivity.animeFocusTag(item.animeId)
            bindSelectionState(item)
        }

        fun updateProbe(visible: Boolean) {
            val focused = itemView.isFocused
            if (visible && probeJob?.isActive == true && probeFocused == focused) return
            probeJob?.cancel()
            probeJob = null
            binding.availabilityBadge.visibility = View.GONE
            val id = boundItem?.animeId ?: return
            if (!visible || id <= 0L) return
            val owner = itemView.context.findLifecycleOwner() ?: return
            val app = itemView.context.applicationContext as? AgeTvApplication ?: return
            probeFocused = focused
            probeJob = owner.lifecycleScope.launch {
                owner.lifecycle.currentStateFlow.map { it.isAtLeast(Lifecycle.State.RESUMED) }
                    .distinctUntilChanged().collectLatest { resumed ->
                        binding.availabilityBadge.visibility = View.GONE
                        if (!resumed) return@collectLatest
                        delay(if (focused) 250L else 800L)
                        while (true) {
                            if (focused) showProbeBadge(R.string.first_episode_checking, Color.WHITE)
                            val check = app.ageRepository.posterAvailability.check(id, focused)
                            when (check.status) {
                                FirstEpisodeStatus.REACHABLE -> showProbeBadge(R.string.first_episode_reachable, 0xFF9DF3C8.toInt())
                                FirstEpisodeStatus.UNREACHABLE -> showProbeBadge(R.string.first_episode_unreachable, 0xFFFFBAAC.toInt())
                                FirstEpisodeStatus.UNKNOWN -> showProbeBadge(R.string.first_episode_unknown, 0xFFE5D4B1.toInt())
                            }
                            delay(check.remainingMs(System.currentTimeMillis()).coerceAtLeast(1L))
                            binding.availabilityBadge.visibility = View.GONE
                        }
                    }
            }
        }

        private fun showProbeBadge(label: Int, color: Int) {
            binding.availabilityBadge.setText(label)
            binding.availabilityBadge.setTextColor(color)
            binding.availabilityBadge.visibility = View.VISIBLE
        }

        fun bindSelectionState(item: AnimeCard) {
            val selected = item.animeId in selectedIds
            binding.selectionScrim.visibility = if (selectionMode && selected) View.VISIBLE else View.GONE
            binding.selectionText.visibility = if (selectionMode && selected) View.VISIBLE else View.GONE
        }

        fun bindScore(item: AnimeCard) {
            val cachedScore = item.bgmScore.ifBlank { scoreCache[item.animeId].orEmpty() }
            if (cachedScore.isNotBlank()) {
                scoreCache[item.animeId] = cachedScore
                binding.scoreText.text = cachedScore
                binding.scoreText.visibility = View.VISIBLE
                binding.scoreGradient.visibility = View.VISIBLE
                return
            }

            binding.scoreText.visibility = View.GONE
            binding.scoreGradient.visibility = View.GONE
        }

        fun bindCollectionStatus(item: AnimeCard) {
            val app = binding.root.context.applicationContext as? AgeTvApplication
            val status = if (app?.bangumiAccountService?.isLoggedIn() == true) {
                app.bangumiAccountService.cachedCollectionStatus(item.animeId)
            } else {
                null
            }
            if (status == null) {
                binding.collectionBadge.visibility = View.GONE
                return
            }
            binding.collectionBadge.text = status.label
            binding.collectionBadge.setBackgroundResource(R.drawable.bg_badge)
            binding.collectionBadge.setTextColor(when (status) {
                BangumiCollectionStatus.WISH -> Color.parseColor("#D4A843")
                BangumiCollectionStatus.DO -> Color.parseColor("#4A90D9")
                BangumiCollectionStatus.COLLECT -> Color.parseColor("#52B76A")
                BangumiCollectionStatus.ON_HOLD -> Color.parseColor("#D05050")
                BangumiCollectionStatus.DROPPED -> Color.parseColor("#8090A0")
            })
            binding.collectionBadge.visibility = View.VISIBLE
        }
    }

    private fun restartScorePrefetch() {
        if (!prefetchScores) return
        val recyclerView = attachedRecyclerView ?: return
        if (!recyclerView.isAttachedToWindow) return
        val lifecycleOwner = recyclerView.context.findLifecycleOwner() ?: return
        val app = recyclerView.context.applicationContext as? AgeTvApplication ?: return
        cancelScorePrefetch()

        val pendingItems = items.filter { card ->
            card.bgmScore.isBlank() && scoreCache[card.animeId].orEmpty().isBlank()
        }
        if (pendingItems.isEmpty()) return

        val queue = ArrayDeque(pendingItems)
        val generation = synchronized(scorePrefetchLock) {
            ++scorePrefetchGeneration
        }

        scorePrefetchJobs = List(SCORE_PREFETCH_WORKER_COUNT) {
            lifecycleOwner.lifecycleScope.launch {
                while (true) {
                    val next = synchronized(scorePrefetchLock) {
                        if (generation != scorePrefetchGeneration) return@launch
                        queue.removeFirstOrNull()
                    } ?: break
                    if (!inFlightScoreIds.add(next.animeId)) {
                        continue
                    }
                    try {
                        val score = app.ageRepository.ensureBangumiScore(
                            animeId = next.animeId,
                            title = next.title,
                        ).orEmpty()
                        if (generation != scorePrefetchGeneration || score.isBlank()) {
                            continue
                        }
                        scoreCache[next.animeId] = score
                        notifyAnimeIdsChanged(listOf(next.animeId), PAYLOAD_SCORE)
                    } finally {
                        inFlightScoreIds.remove(next.animeId)
                    }
                }
            }
        }
    }

    private fun cancelScorePrefetch() {
        synchronized(scorePrefetchLock) {
            scorePrefetchGeneration += 1
        }
        scorePrefetchJobs.forEach(Job::cancel)
        scorePrefetchJobs = emptyList()
    }

    private tailrec fun Context.findLifecycleOwner(): LifecycleOwner? {
        return when (this) {
            is LifecycleOwner -> this
            is ContextWrapper -> baseContext.findLifecycleOwner()
            else -> null
        }
    }

    private fun rebuildIndex(startIndex: Int = 0) {
        if (startIndex <= 0) {
            indexByAnimeId.clear()
        }
        for (index in startIndex until items.size) {
            indexByAnimeId[items[index].animeId] = index
        }
    }

    private fun notifyAnimeIdsChanged(animeIds: Collection<Long>, payload: String) {
        animeIds.asSequence()
            .mapNotNull(indexByAnimeId::get)
            .distinct()
            .forEach { index -> notifyItemChanged(index, payload) }
    }
}
