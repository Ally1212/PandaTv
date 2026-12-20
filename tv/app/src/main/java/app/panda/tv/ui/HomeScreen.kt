package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.view.FocusFinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.Copy
import app.panda.tv.model.HistoryEntry
import app.panda.tv.model.HomeFeed
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.model.RankBoard
import app.panda.tv.model.Rules
import app.panda.tv.model.Shelf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class HomeScreen(ctx: Context, nav: Navigator, saved: android.os.Bundle? = null) : Screen(ctx, nav) {
    override val activeTab: String = "home"

    private val m = Theme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val container = FrameLayout(ctx).apply {
        clipChildren = true
        clipToPadding = true
        setBackgroundColor(Theme.INK_950)
    }
    private val posterPool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 18) }
    private val widePool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(1, 12) }

    private val homeList = Theme.homeVerticalList(ctx, container).apply {
        setVerticalSpacing(Theme.dp(ctx, 5))
        setPadding(0, 0, 0, Theme.dp(ctx, 44))
        setOnKeyInterceptListener { event ->
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP && selectedPosition == 0) {
                nav.focusTopBar()
                return@setOnKeyInterceptListener true
            }
            val direction = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
                else -> return@setOnKeyInterceptListener false
            }
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyInterceptListener false
            val focused = findFocus() ?: return@setOnKeyInterceptListener false
            val holder = findContainingViewHolder(focused)
            if (holder !is RankViewHolder) return@setOnKeyInterceptListener false
            // At a board's horizontal edge, global geometric focus can choose
            // a top-bar button instead of staying in the visible rank row.
            FocusFinder.getInstance().findNextFocus(holder.itemView as ViewGroup, focused, direction)?.requestFocus(direction)
            true
        }
    }

    private val homeAdapter = HomeAdapter()
    private var feed: HomeFeed? = null
    private var continuePairs: List<Pair<MediaItem, HistoryEntry>> = emptyList()
    private var restoreShelf = saved?.getString("shelf")
    private var lastShelf: String? = null

    override fun saveRoute() = super.saveRoute().apply {
        putString("shelf", restoreShelf ?: if (visible) homeAdapter.keyAt(homeList.selectedPosition) else lastShelf)
    }
    private var loadJob: Job? = null
    private var continueJob: Job? = null
    private var visible = false
    private var destroyed = false

    override val view: View get() = container

    init {
        homeList.adapter = homeAdapter
        load()
    }

    override fun onShown() {
        visible = true
        if (feed != null) refreshContinue()
    }

    override fun onHidden() {
        if (visible) lastShelf = homeAdapter.keyAt(homeList.selectedPosition) ?: lastShelf
        visible = false
        continueJob?.cancel()
    }

    override fun onDestroy() {
        destroyed = true
        visible = false
        loadJob?.cancel()
        scope.cancel()
    }

    private fun load() {
        loadJob?.cancel()
        showLoading()
        loadJob = scope.launch {
            try {
                val initial = nav.app.douban.home { updated ->
                    scope.launch {
                        if (!destroyed) {
                            feed = updated
                            showFeed()
                        }
                    }
                }
                if (destroyed) return@launch
                feed = initial
                refreshContinue()
                showFeed()
            } catch (t: Throwable) {
                if (!destroyed && feed == null) {
                    container.removeAllViews()
                    val errBox = Theme.emptyOrErrorBox(ctx, Copy.errorText(t), Copy.Action.RETRY) { load() }
                    container.addView(errBox)
                }
            }
        }
    }

    private fun enrichEpisodes(item: MediaItem): MediaItem {
        if (item.episodes != null) return item
        return nav.app.playback.knownAvailability(item.id)?.applyTo(item) ?: item
    }

    private fun refreshContinue() {
        continueJob?.cancel()
        if (!visible) return
        val entries = Rules.continuing(nav.app.userStore.get().history).take(14)
        if (entries.isEmpty()) {
            if (continuePairs.isNotEmpty()) {
                continuePairs = emptyList()
                syncBlocks()
            }
            return
        }
        continueJob = scope.launch {
            val items = runCatching { nav.app.douban.byIds(entries.map { it.id }) }.getOrNull() ?: return@launch
            ensureActive()
            if (destroyed) return@launch
            val map = items.associateBy { it.id }
            continuePairs = entries.mapNotNull { h -> map[h.id]?.let { enrichEpisodes(it) to h } }
            syncBlocks()

            val unresolvedSeries = continuePairs
                .map { it.first }
                .filter { it.episodes == null && it.type != MediaType.MOVIE }
                .take(4)
            if (unresolvedSeries.isNotEmpty()) {
                var updatedAny = false
                for (series in unresolvedSeries) {
                    val avail = runCatching {
                        nav.app.playback.availability(series, nav.app.douban.workHints(series.id))
                    }.getOrNull()
                    ensureActive()
                    if (avail?.episodes != null) updatedAny = true
                }
                if (!destroyed && updatedAny) {
                    continuePairs = entries.mapNotNull { h -> map[h.id]?.let { enrichEpisodes(it) to h } }
                    syncBlocks()
                }
            }
        }
    }

    private fun showLoading() {
        container.removeAllViews()
        container.addView(Theme.loadingBox(ctx))
    }

    private fun showFeed() {
        if (homeList.parent == null) {
            container.removeAllViews()
            container.addView(homeList, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        syncBlocks()
    }

    private fun syncBlocks() {
        val current = feed ?: return
        val next = ArrayList<HomeBlock>()
        val featured = current.hero.distinctBy { it.id }
        if (featured.isNotEmpty()) next.add(HomeBlock.Featured(featured))
        val featuredIds = featured.mapTo(HashSet()) { it.id }
        for (s in current.shelves) {
            when (s) {
                is Shelf.ContinueShelf -> if (continuePairs.isNotEmpty()) {
                    val sig = continuePairs.joinToString("|") {
                        "${it.first.id}:${it.first.episodes ?: 0}:${it.second.episode}:${it.second.position.toInt()}"
                    }
                    next.add(HomeBlock.Continue(continuePairs, sig))
                }
                is Shelf.RowShelf -> if (s.items.isNotEmpty()) {
                    next.add(HomeBlock.Row(s.copy(items = s.items.sortedBy { it.id in featuredIds })))
                }
                is Shelf.RankShelf -> if (s.boards.isNotEmpty()) {
                    next.add(HomeBlock.Rank(s.boards))
                }
            }
        }
        homeAdapter.submit(next)
        restoreShelf?.let { key ->
            val index = next.indexOfFirst { it.key == key }
            if (index >= 0) {
                lastShelf = key
                restoreShelf = null
                homeList.selectedPosition = index
            }
        }
    }

    private sealed interface HomeBlock {
        val key: String
        val viewType: Int
        fun sameContent(other: HomeBlock): Boolean

        data class Featured(val items: List<MediaItem>) : HomeBlock {
            override val key: String = "featured"
            override val viewType: Int = TYPE_SHELF_WIDE
            override fun sameContent(other: HomeBlock): Boolean = other is Featured && other.items == items
        }

        data class Continue(val pairs: List<Pair<MediaItem, HistoryEntry>>, val sig: String) : HomeBlock {
            override val key: String = "continue"
            override val viewType: Int = TYPE_SHELF_WIDE
            override fun sameContent(other: HomeBlock): Boolean = other is Continue && other.sig == sig
        }

        data class Row(val shelf: Shelf.RowShelf) : HomeBlock {
            override val key: String = shelf.shelfId
            override val viewType: Int = if (shelf.kind == "wide") TYPE_SHELF_WIDE else TYPE_SHELF_POSTER
            override fun sameContent(other: HomeBlock): Boolean = other is Row && other.shelf.items == shelf.items && other.shelf.title == shelf.title
        }

        data class Rank(val boards: List<RankBoard>) : HomeBlock {
            override val key: String = "rank"
            override val viewType: Int = TYPE_RANK
            override fun sameContent(other: HomeBlock): Boolean = other is Rank && other.boards == boards
        }
    }

    private inner class HomeAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var blocks: List<HomeBlock> = emptyList()

        init {
            setHasStableIds(true)
        }

        fun keyAt(index: Int) = blocks.getOrNull(index)?.key

        fun submit(next: List<HomeBlock>) {
            val previous = blocks
            val changes = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = previous.size
                override fun getNewListSize() = next.size
                override fun areItemsTheSame(old: Int, new: Int) = previous[old].key == next[new].key
                override fun areContentsTheSame(old: Int, new: Int) = previous[old].sameContent(next[new])
                override fun getChangePayload(old: Int, new: Int): Any = PAYLOAD_UPDATE
            })
            blocks = next
            changes.dispatchUpdatesTo(this)
        }

        override fun getItemCount(): Int = blocks.size

        override fun getItemId(position: Int): Long = blocks[position].key.hashCode().toLong()

        override fun getItemViewType(position: Int): Int = blocks[position].viewType

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return when (viewType) {
                TYPE_SHELF_WIDE -> ShelfViewHolder(wide = true)
                TYPE_SHELF_POSTER -> ShelfViewHolder(wide = false)
                else -> RankViewHolder()
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            bindBlock(holder, blocks[position])
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            bindBlock(holder, blocks[position])
        }

        private fun bindBlock(holder: RecyclerView.ViewHolder, block: HomeBlock) {
            when {
                holder is ShelfViewHolder && block is HomeBlock.Featured -> holder.bindFeatured(block.items)
                holder is ShelfViewHolder && block is HomeBlock.Continue -> holder.bindContinue(block.pairs)
                holder is ShelfViewHolder && block is HomeBlock.Row -> holder.bindShelf(block.shelf)
                holder is RankViewHolder && block is HomeBlock.Rank -> holder.bind(block.boards)
            }
        }
    }

    private inner class ShelfViewHolder(private val wide: Boolean) : RecyclerView.ViewHolder(
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = false
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    ) {
        private val root = itemView as LinearLayout
        private val moreBtn = Theme.pillButton(ctx, Copy.Action.MORE, padH = 10, padV = 5, sp = 13f, quiet = true)
        private val head = Theme.sectionHeader(ctx, "", m.pageH, Theme.dp(ctx, 2), moreBtn)
        private val titleTv = head.getChildAt(1) as TextView
        private val rowGrid = Theme.horizontalGrid(ctx, root).apply {
            setItemSpacing(if (wide) m.wideGapH else m.gridGapH)
            setRecycledViewPool(if (wide) widePool else posterPool)
        }
        private val rowFrame = Theme.framedHorizontalRow(
            ctx,
            rowGrid,
            rowHeightPx = if (wide) m.wideRowH else m.posterRowH,
            padTopPx = m.rowPadV,
            padBottomPx = m.rowPadV,
        )
        private val cardsAdapter = CardRowAdapter(wide)

        init {
            root.addView(head)
            rowGrid.adapter = cardsAdapter
            root.addView(rowFrame)
        }

        fun bindShelf(shelf: Shelf.RowShelf) {
            if (titleTv.text.toString() != shelf.title) titleTv.text = shelf.title
            if (moreBtn.visibility != View.VISIBLE) moreBtn.visibility = View.VISIBLE
            moreBtn.setOnClickListener { nav.openChannel(shelf.moreType) }
            cardsAdapter.setItems(shelf.items, emptyMap())
            val index = shelf.items.indexOfFirst { it.id == pendingFocus }
            if (index >= 0) rowGrid.selectedPosition = index
        }

        fun bindFeatured(items: List<MediaItem>) {
            titleTv.text = Copy.Home.FEATURED
            moreBtn.visibility = View.GONE
            cardsAdapter.setItems(items, emptyMap())
            val index = items.indexOfFirst { it.id == pendingFocus }
            if (index >= 0) rowGrid.selectedPosition = index
        }

        fun bindContinue(pairs: List<Pair<MediaItem, HistoryEntry>>) {
            if (titleTv.text.toString() != Copy.Home.CONTINUE) titleTv.text = Copy.Home.CONTINUE
            if (moreBtn.visibility != View.GONE) moreBtn.visibility = View.GONE
            val historyMap = pairs.associate { (it, h) -> it.id to h }
            cardsAdapter.setItems(pairs.map { it.first }, history = historyMap)
        }
    }

    private inner class CardRowAdapter(private val wide: Boolean) : RecyclerView.Adapter<CardRowAdapter.VH>() {
        private var items: List<MediaItem> = emptyList()
        private var history: Map<String, HistoryEntry> = emptyMap()

        init {
            setHasStableIds(true)
        }

        fun setItems(newItems: List<MediaItem>, history: Map<String, HistoryEntry>) {
            if (items == newItems && this.history == history) return
            items = newItems
            this.history = history
            notifyDataSetChanged()
        }

        override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

        override fun getItemViewType(position: Int): Int = if (wide) 1 else 0

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(MediaCardView(ctx, viewType == 1))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val h = history[item.id]
            val sub = if (h != null) Rules.progressText(item, h) else null
            val pct = h?.let { Rules.progressPercent(it) }
            holder.card.bind(nav.app, item, sub, pct)
            holder.card.setOnClickListener {
                if (h != null) nav.openPlayer(item.id) else nav.openDetail(item.id)
            }
        }

        inner class VH(val card: MediaCardView) : RecyclerView.ViewHolder(card)
    }

    private inner class RankViewHolder : RecyclerView.ViewHolder(
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            val hm = Theme.metrics(ctx).pageH
            setPadding(hm, 0, hm, 0)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    ) {
        private val root = itemView as LinearLayout
        private var lastBoards: List<RankBoard> = emptyList()

        fun bind(boards: List<RankBoard>) {
            if (boards == lastBoards) return
            lastBoards = boards
            root.removeAllViews()
            for (i in boards.indices) {
                val b = boards[i]
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    clipChildren = false
                    clipToPadding = false
                    setPadding(Theme.dp(ctx, 16), Theme.dp(ctx, 16), Theme.dp(ctx, 16), Theme.dp(ctx, 14))
                    background = Theme.box(Theme.INK_900, Theme.LINE, radiusDp = 16, ctx = ctx)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i < boards.lastIndex) rightMargin = Theme.dp(ctx, 16)
                    }
                }
                val head = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    clipChildren = false
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = Theme.dp(ctx, 12)
                    }
                }
                head.addView(Theme.label(ctx, b.title, sp = 16.5f, color = Theme.PAPER_100, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                head.addView(Theme.pillButton(ctx, Copy.Action.MORE, padH = 11, padV = 4, sp = 11.5f).apply {
                    setOnClickListener { nav.openChannel(b.moreType) }
                })
                card.addView(head)

                val thumbW = Theme.dp(ctx, 32)
                val thumbH = Theme.dp(ctx, 44)
                b.items.forEachIndexed { rankIdx, item ->
                    val entry = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        isFocusable = true
                        isFocusableInTouchMode = true
                        isClickable = true
                        setPadding(Theme.dp(ctx, 12), Theme.dp(ctx, 8), Theme.dp(ctx, 12), Theme.dp(ctx, 8))
                        background = Theme.focusBox(ctx, Color.TRANSPARENT, Theme.INK_850, normalStroke = 0, radiusDp = 10)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            if (rankIdx < b.items.lastIndex) bottomMargin = Theme.dp(ctx, 4)
                        }
                        setOnClickListener { nav.openDetail(item.id) }
                    }
                    Theme.focusScale(entry, 1.02f)

                    val numColor = if (rankIdx < 3) Theme.AMBER_400 else Theme.PAPER_52
                    entry.addView(Theme.label(ctx, "${rankIdx + 1}", sp = 14.5f, color = numColor, bold = true).apply {
                        layoutParams = LinearLayout.LayoutParams(Theme.dp(ctx, 22), ViewGroup.LayoutParams.WRAP_CONTENT)
                    })

                    val thumbBox = FrameLayout(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(thumbW, thumbH).apply {
                            rightMargin = Theme.dp(ctx, 10)
                        }
                        background = Theme.box(Theme.INK_850, Theme.LINE, radiusDp = 5, ctx = ctx)
                        clipToOutline = true
                    }
                    val thumbIv = FixedSizeImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                    nav.app.images.load(thumbIv, item.poster, thumbW * 2, thumbH * 2)
                    thumbBox.addView(thumbIv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    entry.addView(thumbBox)

                    val textCol = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            rightMargin = Theme.dp(ctx, 8)
                        }
                    }
                    textCol.addView(Theme.label(ctx, item.title, sp = 13.5f, color = Theme.PAPER_100, bold = true, maxLines = 1))
                    Rules.rankSub(item)?.let { rSub ->
                        textCol.addView(Theme.label(ctx, rSub, sp = 11f, color = Theme.PAPER_52, maxLines = 1).apply {
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                topMargin = Theme.dp(ctx, 2)
                            }
                        })
                    }
                    entry.addView(textCol)

                    Rules.scoreText(item)?.let { sc ->
                        entry.addView(Theme.label(ctx, sc, sp = 12.5f, color = Theme.AMBER_400, bold = true))
                    }
                    card.addView(entry)
                }
                root.addView(card)
            }
        }
    }

    companion object {
        private const val TYPE_SHELF_WIDE = 1
        private const val TYPE_SHELF_POSTER = 2
        private const val TYPE_RANK = 3
        private val PAYLOAD_UPDATE = Any()
    }
}
