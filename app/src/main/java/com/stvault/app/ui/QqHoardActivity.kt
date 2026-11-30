package com.stvault.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.stvault.app.R
import com.stvault.app.core.CategoryManager
import com.stvault.app.core.InboxManager
import com.stvault.app.core.QqFeedFile
import com.stvault.app.core.QqFileItem
import com.stvault.app.core.QqFolderItem
import com.stvault.app.core.QqGroup
import com.stvault.app.core.QqOneBotRepository
import com.stvault.app.core.ResourceLibraryRepository
import com.stvault.app.core.SmartImportSummary
import com.stvault.app.core.TavernBridgeManager
import com.stvault.app.core.VaultRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class QqHoardActivity : AppCompatActivity() {

    private lateinit var qqRepo: QqOneBotRepository
    private lateinit var vaultRepo: VaultRepository
    private lateinit var libRepo: ResourceLibraryRepository
    private lateinit var bridge: TavernBridgeManager

    // UI views
    private lateinit var btnBack: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvSubtitle: TextView
    private lateinit var btnAction1: TextView
    private lateinit var btnAction2: TextView
    private lateinit var tabBar: LinearLayout
    private lateinit var tabLeft: TextView
    private lateinit var tabRight: TextView
    private lateinit var subActionBar: LinearLayout
    private lateinit var etSearch: EditText
    private lateinit var busyBanner: LinearLayout
    private lateinit var tvBusy: TextView
    private lateinit var emptyBox: LinearLayout
    private lateinit var tvEmptyTitle: TextView
    private lateinit var tvEmptySub: TextView
    private lateinit var btnEmptyAction: MaterialButton
    private lateinit var recycler: RecyclerView

    // Navigation state
    private var topTab: Int = 0 // 0 = 群列表, 1 = 追新
    private var selectedGroup: QqGroup? = null
    private var groupSubTab: Int = 0 // 0 = 群文件, 1 = 群消息(JSON)
    private val folderStack = ArrayDeque<Pair<String, String>>() // folderId to folderName

    // Data cache
    private var allGroups: List<QqGroup> = emptyList()
    private var currentFolders: List<QqFolderItem> = emptyList()
    private var currentFiles: List<QqFileItem> = emptyList()
    private var currentMsgFiles: List<QqFileItem> = emptyList()
    private var searchQuery: String = ""
    private var isBusy: Boolean = false
    private var cachedHoardLookup: HoardLookup = HoardLookup(emptySet(), emptySet(), null)

    // Display list for RecyclerView
    private sealed class RowItem {
        data class GroupRow(val group: QqGroup, val watched: Boolean) : RowItem()
        data class FolderRow(val folder: QqFolderItem) : RowItem()
        data class FileRow(val file: QqFileItem, val hoarded: Boolean, val installed: Boolean) : RowItem()
        data class FeedRow(val feed: QqFeedFile, val hoarded: Boolean, val installed: Boolean) : RowItem()
    }

    private data class HoardLookup(
        val hoardedKeys: Set<String>,
        val hoardedNames: Set<String>,
        val bridge: TavernBridgeManager?
    ) {
        fun isHoarded(file: QqFileItem): Boolean {
            if (file.uniqueKey in hoardedKeys) return true
            val norm = normalizeName(file.fileName)
            return norm.isNotEmpty() && norm in hoardedNames
        }

        fun isInstalled(file: QqFileItem): Boolean {
            val b = bridge ?: return false
            val stem = file.fileName.substringBeforeLast('.').trim()
            val fn = file.fileName.trim()
            return b.isThemeInstalled(stem, fn) ||
                b.isCharacterInstalled(stem, fn) ||
                b.isWorldBookInstalled(stem, fn) ||
                b.isPresetInstalled(stem, fn)
        }
    }

    private val displayRows = mutableListOf<RowItem>()
    private lateinit var listAdapter: RecyclerView.Adapter<RecyclerView.ViewHolder>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        qqRepo = QqOneBotRepository.getInstance(this)
        vaultRepo = VaultRepository.getInstance(this)
        libRepo = ResourceLibraryRepository.getInstance(this)
        bridge = TavernBridgeManager.getInstance(this)

        buildUi()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackNavigation()
            }
        })

        lifecycleScope.launch {
            cachedHoardLookup = withContext(Dispatchers.IO) { buildHoardLookup() }
            renderUi()
            if (qqRepo.isConfigured()) {
                loadGroupList(silentIfFailed = true)
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun col(id: Int): Int = ContextCompat.getColor(this, id)

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(col(R.color.bg))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(col(R.color.surface))
            setPadding(dp(8), dp(8), dp(10), dp(8))
        }
        btnBack = TextView(this).apply {
            text = "‹"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(R.color.text_primary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { handleBackNavigation() }
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(6)
            }
        }
        tvTitle = TextView(this).apply {
            text = "QQ 囤囤"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(R.color.text_primary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvSubtitle = TextView(this).apply {
            textSize = 11f
            setTextColor(col(R.color.text_muted))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(tvTitle)
        titleCol.addView(tvSubtitle)

        btnAction1 = makeTopPill("刷新")
        btnAction2 = makeTopPill("连接", accent = true)
        topBar.addView(btnBack)
        topBar.addView(titleCol)
        topBar.addView(btnAction1)
        topBar.addView(btnAction2)
        root.addView(topBar)

        root.addView(View(this).apply {
            setBackgroundColor(col(R.color.border))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        // Segmented tab bar
        tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(col(R.color.surface))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val segContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(col(R.color.surface_2))
                setStroke(dp(1), col(R.color.border))
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36))
        }
        tabLeft = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener {
                if (selectedGroup == null) {
                    if (topTab != 0) {
                        topTab = 0
                        renderUi()
                    }
                } else {
                    if (groupSubTab != 0) {
                        groupSubTab = 0
                        renderUi()
                    }
                }
            }
        }
        tabRight = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener {
                if (selectedGroup == null) {
                    if (topTab != 1) {
                        topTab = 1
                        renderUi()
                    }
                } else {
                    if (groupSubTab != 1) {
                        groupSubTab = 1
                        renderUi()
                        if (currentMsgFiles.isEmpty()) loadGroupJsonMessages()
                    }
                }
            }
        }
        segContainer.addView(tabLeft)
        segContainer.addView(tabRight)
        tabBar.addView(segContainer)
        root.addView(tabBar)

        // Sub-action bar (breadcrumb or feed actions)
        subActionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(4))
            visibility = View.GONE
        }
        root.addView(subActionBar)

        // Search box
        etSearch = EditText(this).apply {
            hint = "搜索群名或文件名..."
            textSize = 13f
            setTextColor(col(R.color.text_primary))
            setHintTextColor(col(R.color.text_muted))
            isSingleLine = true
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(col(R.color.surface_2))
                setStroke(dp(1), col(R.color.border))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(12), dp(6), dp(12), dp(6))
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString()?.trim().orEmpty()
                    rebuildDisplayRows()
                }
            })
        }
        root.addView(etSearch)

        // Busy banner
        busyBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(col(R.color.surface_2))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.GONE
        }
        val pb = ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(10) }
        }
        tvBusy = TextView(this).apply {
            textSize = 12.5f
            setTextColor(col(R.color.text_primary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        busyBanner.addView(pb)
        busyBanner.addView(tvBusy)
        root.addView(busyBanner)

        // Empty state
        emptyBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(56), dp(28), dp(56))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        tvEmptyTitle = TextView(this).apply {
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(R.color.text_primary))
            gravity = Gravity.CENTER
        }
        tvEmptySub = TextView(this).apply {
            textSize = 12.5f
            setTextColor(col(R.color.text_muted))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(16))
        }
        btnEmptyAction = MaterialButton(this).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(R.color.on_accent))
            backgroundTintList = ColorStateList.valueOf(col(R.color.accent))
            cornerRadius = dp(10)
            insetTop = 0
            insetBottom = 0
        }
        emptyBox.addView(tvEmptyTitle)
        emptyBox.addView(tvEmptySub)
        emptyBox.addView(btnEmptyAction)
        root.addView(emptyBox)

        // RecyclerView
        recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@QqHoardActivity)
            setPadding(dp(12), dp(4), dp(12), dp(16))
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        setupAdapter()
        recycler.adapter = listAdapter
        root.addView(recycler)

        setContentView(root)
    }

    private fun makeTopPill(label: String, accent: Boolean = false): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        setTypeface(null, Typeface.BOLD)
        setTextColor(col(if (accent) R.color.on_accent else R.color.text_primary))
        background = GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            setColor(col(if (accent) R.color.accent else R.color.surface_2))
            if (!accent) setStroke(dp(1), col(R.color.border))
        }
        setPadding(dp(10), dp(6), dp(10), dp(6))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = dp(6) }
    }

    private fun makeChipBtn(label: String, accent: Boolean = false, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        setTypeface(null, if (accent) Typeface.BOLD else Typeface.NORMAL)
        setTextColor(col(if (accent) R.color.on_accent else R.color.text_primary))
        background = GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            setColor(col(if (accent) R.color.accent else R.color.surface_2))
            if (!accent) setStroke(dp(1), col(R.color.border))
        }
        setPadding(dp(11), dp(6), dp(11), dp(6))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun setupAdapter() {
        listAdapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val card = LinearLayout(this@QqHoardActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(col(R.color.surface_2))
                        setStroke(dp(1), col(R.color.border))
                    }
                    setPadding(dp(13), dp(10), dp(13), dp(10))
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }
                val topRow = LinearLayout(this@QqHoardActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val dot = View(this@QqHoardActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(7) }
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(col(R.color.accent))
                    }
                    visibility = View.GONE
                }
                val tvMain = TextView(this@QqHoardActivity).apply {
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(col(R.color.text_primary))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvBadge = TextView(this@QqHoardActivity).apply {
                    textSize = 10.5f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                }
                topRow.addView(dot)
                topRow.addView(tvMain)
                topRow.addView(tvBadge)

                val tvSub = TextView(this@QqHoardActivity).apply {
                    textSize = 11.5f
                    setTextColor(col(R.color.text_muted))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(4), 0, 0)
                }
                card.addView(topRow)
                card.addView(tvSub)
                card.tag = arrayOf(dot, tvMain, tvBadge, tvSub)
                return object : RecyclerView.ViewHolder(card) {}
            }

            override fun getItemCount(): Int = displayRows.size

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val card = holder.itemView as LinearLayout
                @Suppress("UNCHECKED_CAST")
                val views = card.tag as Array<View>
                val dot = views[0]
                val tvMain = views[1] as TextView
                val tvBadge = views[2] as TextView
                val tvSub = views[3] as TextView

                fun showBadge(text: String, accent: Boolean) {
                    tvBadge.visibility = View.VISIBLE
                    tvBadge.text = text
                    tvBadge.setTextColor(col(if (accent) R.color.on_accent else R.color.text_muted))
                    tvBadge.background = GradientDrawable().apply {
                        cornerRadius = dp(6).toFloat()
                        setColor(col(if (accent) R.color.accent else R.color.surface))
                        if (!accent) setStroke(dp(1), col(R.color.border))
                    }
                }

                when (val row = displayRows[position]) {
                    is RowItem.GroupRow -> {
                        dot.visibility = View.GONE
                        tvMain.text = row.group.groupName
                        tvMain.setTextColor(col(R.color.text_primary))
                        if (row.watched) {
                            showBadge("★ 追新", true)
                        } else {
                            tvBadge.visibility = View.GONE
                        }
                        val members = if (row.group.memberCount > 0) " · ${row.group.memberCount} 人" else ""
                        tvSub.text = "群号 ${row.group.groupId}$members"
                        card.setOnClickListener { openGroup(row.group) }
                        card.setOnLongClickListener {
                            val nowWatched = qqRepo.toggleWatchGroup(row.group)
                            toast(if (nowWatched) "已收藏到追新：${row.group.groupName}" else "已取消收藏")
                            rebuildDisplayRows()
                            true
                        }
                    }

                    is RowItem.FolderRow -> {
                        dot.visibility = View.GONE
                        tvMain.text = "📁 ${row.folder.folderName}"
                        tvMain.setTextColor(col(R.color.text_primary))
                        if (row.folder.totalFileCount > 0) {
                            showBadge("${row.folder.totalFileCount} 个文件", false)
                        } else {
                            tvBadge.visibility = View.GONE
                        }
                        val creator = row.folder.creatorName.takeIf { it.isNotBlank() }?.let { "创建者 $it · " }.orEmpty()
                        tvSub.text = "${creator}点击进入文件夹"
                        card.setOnClickListener { enterFolder(row.folder) }
                        card.setOnLongClickListener(null)
                    }

                    is RowItem.FileRow -> {
                        dot.visibility = View.GONE
                        tvMain.text = row.file.fileName
                        tvMain.setTextColor(col(if (row.hoarded) R.color.text_muted else R.color.text_primary))
                        when {
                            row.hoarded && row.installed -> showBadge("已囤·已装", false)
                            row.hoarded -> showBadge("已囤", false)
                            row.installed -> showBadge("已装", false)
                            else -> tvBadge.visibility = View.GONE
                        }
                        tvSub.text = formatFileMeta(row.file)
                        card.setOnClickListener { showSingleFileActions(row.file) }
                        card.setOnLongClickListener(null)
                    }

                    is RowItem.FeedRow -> {
                        dot.visibility = if (row.feed.read) View.GONE else View.VISIBLE
                        tvMain.text = row.feed.fileName
                        tvMain.setTextColor(col(if (row.feed.read || row.hoarded) R.color.text_muted else R.color.text_primary))
                        when {
                            row.hoarded && row.installed -> showBadge("已囤·已装", false)
                            row.hoarded -> showBadge("已囤", false)
                            row.installed -> showBadge("已装", false)
                            else -> tvBadge.visibility = View.GONE
                        }
                        val folderTag = row.feed.folderName.takeIf { it.isNotBlank() }?.let { "/$it" }.orEmpty()
                        val uploader = row.feed.uploaderName.ifBlank { row.feed.uploaderUid }.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                        tvSub.text = "${row.feed.groupName}$folderTag$uploader · ${formatSize(row.feed.fileSize)} · ${formatTime(row.feed.uploadTimeSec)}"
                        card.setOnClickListener {
                            qqRepo.markFeedRead(row.feed.key)
                            renderUi()
                            showSingleFileActions(row.feed.toFileItem())
                        }
                        card.setOnLongClickListener(null)
                    }
                }
            }
        }
    }

    private fun handleBackNavigation() {
        val g = selectedGroup
        if (g != null) {
            if (groupSubTab == 0 && folderStack.isNotEmpty()) {
                folderStack.removeLast()
                loadCurrentGroupFolder()
                return
            }
            selectedGroup = null
            groupSubTab = 0
            folderStack.clear()
            currentFolders = emptyList()
            currentFiles = emptyList()
            currentMsgFiles = emptyList()
            searchQuery = ""
            etSearch.setText("")
            renderUi()
            return
        }
        finish()
    }

    private fun renderUi() {
        val g = selectedGroup
        val unread = qqRepo.getUnreadCount()

        fun styleSeg(tv: TextView, selected: Boolean, label: String) {
            tv.text = label
            tv.setTextColor(col(if (selected) R.color.on_accent else R.color.text_muted))
            tv.background = if (selected) {
                GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(col(R.color.accent))
                }
            } else null
        }

        if (g == null) {
            tvTitle.text = "QQ 囤囤"
            val prof = qqRepo.getProfileDisplayName()
            val login = qqRepo.getLastLoginDisplay()
            tvSubtitle.text = when {
                !qqRepo.isConfigured() -> "未配置 OneBot 连接"
                login.isNotBlank() -> "$prof · $login"
                else -> "$prof · ${qqRepo.getProfileUrl()}"
            }
            styleTopPill(btnAction1, if (topTab == 1) "巡检" else "刷新", accent = false)
            btnAction1.setOnClickListener {
                if (topTab == 1) runWatchedSweep() else loadGroupList(silentIfFailed = false)
            }
            styleTopPill(btnAction2, "连接", accent = true)
            btnAction2.setOnClickListener { showConnectionSheet() }

            styleSeg(tabLeft, topTab == 0, "群列表")
            styleSeg(tabRight, topTab == 1, if (unread > 0) "追新 $unread" else "追新")

            etSearch.hint = if (topTab == 0) "搜索群名或群号..." else "搜索新文件名或群名..."

            subActionBar.removeAllViews()
            if (topTab == 1) {
                subActionBar.visibility = View.VISIBLE
                subActionBar.addView(makeChipBtn("一键巡检", accent = true) { runWatchedSweep() })
                subActionBar.addView(makeChipBtn("囤未读") {
                    val unreadItems = qqRepo.getFeed().filter { !it.read }.map { it.toFileItem() }
                    if (unreadItems.isEmpty()) {
                        toast("暂无未读新文件")
                    } else {
                        openBatchHoardPicker("QQ 追新未读", unreadItems, markFeedKeysOnDone = true)
                    }
                })
                subActionBar.addView(makeChipBtn("已读 ▾") {
                    VaultSheets.actionList(
                        ctx = this,
                        title = "已读管理",
                        actions = listOf(
                            SheetAction("全部标为已读") {
                                qqRepo.markAllFeedRead()
                                renderUi()
                                toast("已全部标为已读")
                            },
                            SheetAction("清空已读") {
                                val removed = qqRepo.clearReadFeed()
                                renderUi()
                                toast(if (removed > 0) "已清空 $removed 条已读" else "暂无已读记录")
                            }
                        )
                    )
                })
            } else {
                subActionBar.visibility = View.GONE
            }
        } else {
            tvTitle.text = g.groupName
            val curFolderName = folderStack.lastOrNull()?.second
            tvSubtitle.text = when {
                groupSubTab == 1 -> "群消息 · 仅扫描 JSON 文件"
                !curFolderName.isNullOrBlank() -> "群文件 / $curFolderName"
                else -> "群文件 · 根目录"
            }
            val watched = qqRepo.isGroupWatched(g.groupId)
            styleTopPill(btnAction1, if (watched) "★ 已追" else "☆ 追新", accent = false)
            btnAction1.setOnClickListener {
                val now = qqRepo.toggleWatchGroup(g)
                toast(if (now) "已加入追新列表" else "已移出追新列表")
                renderUi()
            }
            styleTopPill(btnAction2, "批量囤入", accent = true)
            btnAction2.setOnClickListener {
                val pool = if (groupSubTab == 0) currentFiles else currentMsgFiles
                if (pool.isEmpty()) {
                    toast("当前列表暂无可囤入文件")
                } else {
                    val pickerTitle = if (groupSubTab == 0) "${g.groupName} · 群文件" else "${g.groupName} · 群消息 JSON"
                    openBatchHoardPicker(pickerTitle, pool)
                }
            }

            styleSeg(tabLeft, groupSubTab == 0, "群文件")
            styleSeg(tabRight, groupSubTab == 1, "群消息(JSON)")
            etSearch.hint = "搜索文件名或上传者..."

            subActionBar.removeAllViews()
            if (groupSubTab == 0 && folderStack.isNotEmpty()) {
                subActionBar.visibility = View.VISIBLE
                subActionBar.addView(makeChipBtn("← 返回上级") { handleBackNavigation() })
                subActionBar.addView(makeChipBtn("刷新") { loadCurrentGroupFolder() })
            } else if (groupSubTab == 1) {
                subActionBar.visibility = View.VISIBLE
                subActionBar.addView(makeChipBtn("重新扫描近期 JSON") { loadGroupJsonMessages() })
            } else {
                subActionBar.visibility = View.GONE
            }
        }

        rebuildDisplayRows()
    }

    private fun styleTopPill(tv: TextView, label: String, accent: Boolean) {
        tv.text = label
        tv.setTextColor(col(if (accent) R.color.on_accent else R.color.text_primary))
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(9).toFloat()
            setColor(col(if (accent) R.color.accent else R.color.surface_2))
            if (!accent) setStroke(dp(1), col(R.color.border))
        }
    }

    private fun rebuildDisplayRows() {
        displayRows.clear()
        val q = searchQuery.lowercase()
        val g = selectedGroup

        if (g == null) {
            if (topTab == 0) {
                val watchedIds = qqRepo.getWatchedGroups().map { it.groupId }.toHashSet()
                val sorted = allGroups
                    .filter { q.isEmpty() || it.groupName.lowercase().contains(q) || it.groupId.toString().contains(q) }
                    .sortedWith(compareByDescending<QqGroup> { it.groupId in watchedIds }.thenBy { it.groupName })
                sorted.forEach { displayRows.add(RowItem.GroupRow(it, it.groupId in watchedIds)) }

                if (displayRows.isEmpty()) {
                    showEmpty(
                        title = if (!qqRepo.isConfigured()) "先配置 OneBot 连接" else "暂无群列表",
                        sub = if (!qqRepo.isConfigured()) "支持电脑版 NapCat 或手机 Termux 版 NapCat，只需填 HTTP 地址与 Token。"
                        else "请确认电脑或 Termux 中的 NapCat 已启动，点击下方刷新重试。",
                        btnLabel = if (!qqRepo.isConfigured()) "配置连接" else "刷新群列表"
                    ) {
                        if (!qqRepo.isConfigured()) showConnectionSheet() else loadGroupList(silentIfFailed = false)
                    }
                } else {
                    hideEmpty()
                }
            } else {
                val feed = qqRepo.getFeed().filter {
                    q.isEmpty() || it.fileName.lowercase().contains(q) || it.groupName.lowercase().contains(q) || it.uploaderName.lowercase().contains(q)
                }
                feed.forEach { f ->
                    val item = f.toFileItem()
                    displayRows.add(
                        RowItem.FeedRow(
                            feed = f,
                            hoarded = cachedHoardLookup.isHoarded(item),
                            installed = cachedHoardLookup.isInstalled(item)
                        )
                    )
                }
                if (displayRows.isEmpty()) {
                    val watchedCount = qqRepo.getWatchedGroups().size
                    showEmpty(
                        title = if (watchedCount == 0) "还没有收藏追新群" else "暂无新文件",
                        sub = if (watchedCount == 0) "先在「群列表」里点进常用资源群，点右上角「☆ 追新」（或长按群名）即可收藏。"
                        else "已收藏 $watchedCount 个 QQ 群，点击下方「一键巡检」拉取最新上传的群文件。",
                        btnLabel = if (watchedCount == 0) "去选群" else "一键巡检"
                    ) {
                        if (watchedCount == 0) {
                            topTab = 0
                            renderUi()
                        } else {
                            runWatchedSweep()
                        }
                    }
                } else {
                    hideEmpty()
                }
            }
        } else {
            if (groupSubTab == 0) {
                currentFolders
                    .filter { q.isEmpty() || it.folderName.lowercase().contains(q) }
                    .forEach { displayRows.add(RowItem.FolderRow(it)) }
                currentFiles
                    .filter { q.isEmpty() || it.fileName.lowercase().contains(q) || it.uploaderName.lowercase().contains(q) }
                    .forEach { f ->
                        displayRows.add(
                            RowItem.FileRow(
                                file = f,
                                hoarded = cachedHoardLookup.isHoarded(f),
                                installed = cachedHoardLookup.isInstalled(f)
                            )
                        )
                    }
                if (displayRows.isEmpty() && !isBusy) {
                    showEmpty(
                        title = "当前目录没有文件",
                        sub = "可以返回上级查看其他文件夹，或切换到「群消息(JSON)」扫描聊天记录里的 JSON 文件。",
                        btnLabel = "刷新"
                    ) { loadCurrentGroupFolder() }
                } else {
                    hideEmpty()
                }
            } else {
                currentMsgFiles
                    .filter { q.isEmpty() || it.fileName.lowercase().contains(q) || it.uploaderName.lowercase().contains(q) }
                    .forEach { f ->
                        displayRows.add(
                            RowItem.FileRow(
                                file = f,
                                hoarded = cachedHoardLookup.isHoarded(f),
                                installed = cachedHoardLookup.isInstalled(f)
                            )
                        )
                    }
                if (displayRows.isEmpty() && !isBusy) {
                    showEmpty(
                        title = "近期群消息未发现 JSON 文件",
                        sub = "群消息模式仅扫描最近聊天中的 .json 文件（已自动忽略普通图片与表情包）。",
                        btnLabel = "重新扫描"
                    ) { loadGroupJsonMessages() }
                } else {
                    hideEmpty()
                }
            }
        }

        listAdapter.notifyDataSetChanged()
    }

    private fun showEmpty(title: String, sub: String, btnLabel: String, onClick: () -> Unit) {
        emptyBox.visibility = View.VISIBLE
        recycler.visibility = View.GONE
        tvEmptyTitle.text = title
        tvEmptySub.text = sub
        btnEmptyAction.text = btnLabel
        btnEmptyAction.setOnClickListener { onClick() }
    }

    private fun hideEmpty() {
        emptyBox.visibility = View.GONE
        recycler.visibility = View.VISIBLE
    }

    private fun setBusy(busy: Boolean, label: String = "") {
        isBusy = busy
        busyBanner.visibility = if (busy) View.VISIBLE else View.GONE
        if (label.isNotBlank()) tvBusy.text = label
    }

    // ================== Connection Config Sheet ==================

    private fun showConnectionSheet() {
        val sheet = BottomSheetDialog(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_bottom_sheet)
            setPadding(dp(20), dp(12), dp(20), dp(22))
        }
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
            setBackgroundResource(R.drawable.bg_pill_accent)
        })
        root.addView(TextView(this).apply {
            text = "QQ OneBot 连接配置"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(R.color.text_primary))
        })
        root.addView(TextView(this).apply {
            text = "支持电脑端 NapCat 与手机本机 Termux NapCat，可一键切换预设。"
            textSize = 12f
            setTextColor(col(R.color.text_muted))
            setPadding(0, dp(4), 0, dp(12))
        })

        var chosenProfile = qqRepo.getActiveProfile()
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        val etUrl = EditText(this).apply {
            hint = "例如：http://192.168.1.100:3000"
            textSize = 13.5f
            setTextColor(col(R.color.text_primary))
            setHintTextColor(col(R.color.text_muted))
            isSingleLine = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(col(R.color.surface_2))
                setStroke(dp(1), col(R.color.border))
            }
        }
        val etToken = EditText(this).apply {
            hint = "OneBot Token（未设置可留空）"
            textSize = 13.5f
            setTextColor(col(R.color.text_primary))
            setHintTextColor(col(R.color.text_muted))
            isSingleLine = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(col(R.color.surface_2))
                setStroke(dp(1), col(R.color.border))
            }
        }

        val profiles = listOf(
            QqOneBotRepository.PROFILE_PC to "电脑端",
            QqOneBotRepository.PROFILE_TERMUX to "本机 Termux",
            QqOneBotRepository.PROFILE_CUSTOM to "自定义"
        )
        val profileButtons = mutableListOf<Pair<String, TextView>>()
        fun refreshProfileChips() {
            for ((key, tv) in profileButtons) {
                val sel = key == chosenProfile
                tv.setTextColor(col(if (sel) R.color.on_accent else R.color.text_muted))
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(col(if (sel) R.color.accent else R.color.surface_2))
                    if (!sel) setStroke(dp(1), col(R.color.border))
                }
            }
            etUrl.setText(qqRepo.getProfileUrl(chosenProfile))
            etToken.setText(qqRepo.getProfileToken(chosenProfile))
        }

        for ((key, label) in profiles) {
            val tv = TextView(this).apply {
                text = label
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener {
                    chosenProfile = key
                    refreshProfileChips()
                }
            }
            profileButtons.add(key to tv)
            presetRow.addView(tv)
        }
        refreshProfileChips()
        root.addView(presetRow)

        root.addView(TextView(this).apply {
            text = "HTTP 地址"
            textSize = 11.5f
            setTextColor(col(R.color.text_muted))
            setPadding(0, 0, 0, dp(4))
        })
        root.addView(etUrl)
        root.addView(TextView(this).apply {
            text = "Access Token（可选）"
            textSize = 11.5f
            setTextColor(col(R.color.text_muted))
            setPadding(0, dp(10), 0, dp(4))
        })
        root.addView(etToken)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val btnTest = MaterialButton(this).apply {
            text = "测试连接"
            textSize = 13f
            setTextColor(col(R.color.text_primary))
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            strokeColor = ColorStateList.valueOf(col(R.color.border))
            strokeWidth = dp(1)
            cornerRadius = dp(11)
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) }
            setOnClickListener {
                qqRepo.saveProfileConfig(chosenProfile, etUrl.text.toString(), etToken.text.toString())
                isEnabled = false
                text = "测试中..."
                lifecycleScope.launch {
                    val res = withContext(Dispatchers.IO) { qqRepo.testConnection() }
                    isEnabled = true
                    text = "测试连接"
                    if (res.isSuccess) {
                        val info = res.getOrThrow()
                        toast("连接成功：${info.nickname.ifBlank { info.userId.toString() }}")
                        renderUi()
                    } else {
                        toast(res.exceptionOrNull()?.message ?: "连接失败")
                    }
                }
            }
        }
        val btnSave = MaterialButton(this).apply {
            text = "保存并加载群"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(R.color.on_accent))
            backgroundTintList = ColorStateList.valueOf(col(R.color.accent))
            cornerRadius = dp(11)
            insetTop = 0
            insetBottom = 0
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1.3f)
            setOnClickListener {
                qqRepo.saveProfileConfig(chosenProfile, etUrl.text.toString(), etToken.text.toString())
                sheet.dismiss()
                renderUi()
                loadGroupList(silentIfFailed = false)
            }
        }
        btnRow.addView(btnTest)
        btnRow.addView(btnSave)
        root.addView(btnRow)

        sheet.setContentView(root)
        sheet.setOnShowListener {
            val bs = sheet.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            bs?.setBackgroundColor(Color.TRANSPARENT)
            if (bs != null) BottomSheetBehavior.from(bs).state = BottomSheetBehavior.STATE_EXPANDED
        }
        sheet.show()
    }

    // ================== Data Loading ==================

    private fun loadGroupList(silentIfFailed: Boolean) {
        setBusy(true, "正在连接 OneBot 拉取群列表...")
        lifecycleScope.launch {
            val loginRes = withContext(Dispatchers.IO) { qqRepo.testConnection() }
            val groupsRes = withContext(Dispatchers.IO) { qqRepo.fetchGroupList() }
            setBusy(false)
            if (groupsRes.isSuccess) {
                allGroups = groupsRes.getOrThrow()
                renderUi()
                if (!silentIfFailed) {
                    val nick = loginRes.getOrNull()?.nickname.orEmpty()
                    val prefix = if (nick.isNotBlank()) "已连上 $nick，" else ""
                    toast("${prefix}加载 ${allGroups.size} 个 QQ 群")
                }
            } else {
                renderUi()
                if (!silentIfFailed) {
                    toast(groupsRes.exceptionOrNull()?.message ?: "拉取群列表失败")
                }
            }
        }
    }

    private fun openGroup(group: QqGroup) {
        selectedGroup = group
        groupSubTab = 0
        folderStack.clear()
        currentFolders = emptyList()
        currentFiles = emptyList()
        currentMsgFiles = emptyList()
        searchQuery = ""
        etSearch.setText("")
        renderUi()
        loadCurrentGroupFolder()
    }

    private fun enterFolder(folder: QqFolderItem) {
        folderStack.addLast(folder.folderId to folder.folderName)
        renderUi()
        loadCurrentGroupFolder()
    }

    private fun loadCurrentGroupFolder() {
        val g = selectedGroup ?: return
        val top = folderStack.lastOrNull()
        val folderId = top?.first.orEmpty()
        val folderName = top?.second.orEmpty()
        setBusy(true, "正在加载 ${folderName.ifBlank { g.groupName }} 的群文件...")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                qqRepo.fetchGroupFiles(g.groupId, g.groupName, folderId, folderName)
            }
            cachedHoardLookup = withContext(Dispatchers.IO) { buildHoardLookup() }
            setBusy(false)
            if (res.isSuccess) {
                val listing = res.getOrThrow()
                currentFolders = listing.folders
                currentFiles = listing.files
                renderUi()
            } else {
                toast(res.exceptionOrNull()?.message ?: "加载群文件失败")
                renderUi()
            }
        }
    }

    private fun loadGroupJsonMessages() {
        val g = selectedGroup ?: return
        setBusy(true, "正在扫描 ${g.groupName} 近期群消息中的 JSON 文件...")
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                qqRepo.fetchGroupJsonMessages(g.groupId, g.groupName, count = 100)
            }
            cachedHoardLookup = withContext(Dispatchers.IO) { buildHoardLookup() }
            setBusy(false)
            if (res.isSuccess) {
                currentMsgFiles = res.getOrThrow()
                renderUi()
                toast("扫描完成，找到 ${currentMsgFiles.size} 个 JSON 文件")
            } else {
                toast(res.exceptionOrNull()?.message ?: "拉取群消息失败")
                renderUi()
            }
        }
    }

    private fun runWatchedSweep() {
        if (isBusy) return
        setBusy(true, "正在巡检收藏的 QQ 群...")
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) {
                qqRepo.sweepWatchedGroups { msg ->
                    runOnUiThread { tvBusy.text = msg }
                }
            }
            cachedHoardLookup = withContext(Dispatchers.IO) { buildHoardLookup() }
            setBusy(false)
            renderUi()
            val toastMsg = when {
                summary.errorHint != null -> summary.errorHint
                summary.newCount > 0 -> "巡检 ${summary.checkedGroups} 个群，发现 ${summary.newCount} 个新文件"
                else -> "巡检完成（${summary.checkedGroups} 个群），暂无新文件"
            }
            toast(toastMsg)
        }
    }

    // ================== Single & Batch Hoard ==================

    private fun showSingleFileActions(file: QqFileItem) {
        val suggested = suggestAuthorTagPath(file.uploaderName, file.uploaderUid)
        VaultSheets.actionList(
            ctx = this,
            title = file.fileName,
            actions = listOf(
                SheetAction("带标签囤入", if (suggested.isNotBlank()) "推荐标签：$suggested" else "自定义作者/分类标签") {
                    promptTagsAndHoard(listOf(file), markFeedKeysOnDone = (selectedGroup == null && topTab == 1))
                },
                SheetAction("仅囤入", "不附加标签，直接入库") {
                    runBatchHoard(listOf(file), emptyList(), markFeedKeysOnDone = (selectedGroup == null && topTab == 1))
                }
            )
        )
    }

    private fun openBatchHoardPicker(
        title: String,
        files: List<QqFileItem>,
        markFeedKeysOnDone: Boolean = false
    ) {
        val byId = LinkedHashMap<String, QqFileItem>()
        files.forEach { byId[it.uniqueKey] = it }

        var hoardedCount = 0
        val pickerItems = files.map { f ->
            val hoarded = cachedHoardLookup.isHoarded(f)
            val installed = cachedHoardLookup.isInstalled(f)
            if (hoarded) hoardedCount++
            val badge = when {
                hoarded && installed -> "[已囤·已装] "
                hoarded -> "[已囤] "
                installed -> "[已装] "
                else -> ""
            }
            PickerItem(
                id = f.uniqueKey,
                title = "$badge${f.fileName}",
                subtitle = formatFileMeta(f)
            )
        }

        val sheetTitle = if (hoardedCount > 0) {
            "$title (${files.size} · 已囤 $hoardedCount)"
        } else {
            "$title (${files.size})"
        }

        val extChips = listOf<Pair<String, (PickerItem) -> Boolean>>(
            "全部" to { true },
            ".json" to { (byId[it.id]?.fileName ?: "").endsWith(".json", true) },
            ".zip" to { (byId[it.id]?.fileName ?: "").endsWith(".zip", true) },
            ".txt" to { (byId[it.id]?.fileName ?: "").endsWith(".txt", true) },
            "未囤" to { byId[it.id]?.let { f -> !cachedHoardLookup.isHoarded(f) } ?: true }
        )

        VaultSheets.multiSelect(
            ctx = this,
            title = sheetTitle,
            items = pickerItems,
            preselectedIds = emptySet(),
            primaryConfirmText = "带标签囤入",
            secondaryConfirm = "仅囤入" to { picked ->
                val chosen = picked.mapNotNull { byId[it] }
                if (chosen.isEmpty()) toast("请先勾选要囤入的文件")
                else runBatchHoard(chosen, emptyList(), markFeedKeysOnDone)
            },
            showSelectionTools = true,
            searchHint = "搜索文件名或上传者...",
            filterChips = extChips
        ) { picked ->
            val chosen = picked.mapNotNull { byId[it] }
            if (chosen.isEmpty()) {
                toast("未勾选任何文件")
            } else {
                promptTagsAndHoard(chosen, markFeedKeysOnDone)
            }
        }
    }

    private fun promptTagsAndHoard(chosen: List<QqFileItem>, markFeedKeysOnDone: Boolean) {
        val firstWithUploader = chosen.firstOrNull { it.uploaderUid.isNotBlank() || it.uploaderName.isNotBlank() }
        val refUid = firstWithUploader?.uploaderUid.orEmpty()
        val refName = firstWithUploader?.uploaderName.orEmpty()
        val suggested = suggestAuthorTagPath(refName, refUid)
        VaultSheets.input(
            ctx = this,
            title = "确认分类标签",
            message = "已按上传者 QQ 号记住对应分类（改群名片也能识别）；多个标签用空格隔开。",
            initialValue = suggested,
            hint = "例如：作者/某某 古风",
            confirmText = "确认囤入 (${chosen.size})"
        ) { raw ->
            val tags = raw.trim()
                .split(Regex("""[\s,，、;；]+"""))
                .map { it.trim().trimStart('#').trim('/') }
                .filter { it.isNotBlank() }
                .distinct()
            if (tags.isNotEmpty() && (refUid.isNotBlank() || refName.isNotBlank())) {
                saveAuthorAlias(refUid, refName, tags.first())
            }
            runBatchHoard(chosen, tags, markFeedKeysOnDone)
        }
    }

    private fun runBatchHoard(
        items: List<QqFileItem>,
        overrideTags: List<String>,
        markFeedKeysOnDone: Boolean
    ) {
        setBusy(true, "正在囤入 (1/${items.size})：${items.first().fileName}")
        lifecycleScope.launch(Dispatchers.IO) {
            val summary = SmartImportSummary()
            var resolvedFail = 0
            for ((idx, item) in items.withIndex()) {
                runOnUiThread {
                    tvBusy.text = "正在囤入 (${idx + 1}/${items.size})：${item.fileName}"
                }
                val url = qqRepo.resolveFileDownloadUrl(item)
                if (url.isNullOrBlank()) {
                    resolvedFail++
                    summary.skipped++
                    continue
                }
                val ok = InboxManager.downloadAndImportSingleUrl(
                    context = this@QqHoardActivity,
                    url = url,
                    fallbackName = item.fileName,
                    extraTags = overrideTags,
                    summary = summary
                )
                if (ok) {
                    qqRepo.rememberHoardedFileKey(item.uniqueKey)
                    if (markFeedKeysOnDone) qqRepo.markFeedRead(item.uniqueKey)
                }
            }
            cachedHoardLookup = buildHoardLookup()
            withContext(Dispatchers.Main) {
                setBusy(false)
                renderUi()
                val msg = if (resolvedFail > 0 && summary.totalImported == 0 && summary.duplicates == 0) {
                    "获取文件直链失败（$resolvedFail 个），请确认 OneBot 在线"
                } else {
                    summary.formatMessage()
                }
                toast(msg)
            }
        }
    }

    // ================== Author Alias & Hoard Lookup Helpers ==================

    private fun buildHoardLookup(): HoardLookup {
        val hoardedNames = HashSet<String>()

        vaultRepo.getAllSources().forEach { s ->
            normalizeName(s.name).takeIf { it.isNotEmpty() }?.let { hoardedNames.add(it) }
            normalizeName(s.fileName).takeIf { it.isNotEmpty() }?.let { hoardedNames.add(it) }
        }
        libRepo.getAllCharacters().forEach { c ->
            normalizeName(c.name).takeIf { it.isNotEmpty() }?.let { hoardedNames.add(it) }
            normalizeName(c.fileName).takeIf { it.isNotEmpty() }?.let { hoardedNames.add(it) }
        }
        libRepo.getAllWorldBooks().forEach { w ->
            normalizeName(w.name).takeIf { it.isNotEmpty() }?.let { hoardedNames.add(it) }
            normalizeName(w.fileName).takeIf { it.isNotEmpty() }?.let { hoardedNames.add(it) }
        }
        libRepo.getAllPresets().forEach { p ->
            normalizeName(p.name).takeIf { it.isNotEmpty() }?.let { hoardedNames.add(it) }
            normalizeName(p.fileName).takeIf { it.isNotEmpty() }?.let { hoardedNames.add(it) }
        }
        libRepo.getAllComponents().forEach { c ->
            normalizeName(c.name).takeIf { it.isNotEmpty() }?.let { hoardedNames.add(it) }
            normalizeName(c.fileName).takeIf { it.isNotEmpty() }?.let { hoardedNames.add(it) }
        }

        return HoardLookup(
            hoardedKeys = qqRepo.getHoardedFileKeys(),
            hoardedNames = hoardedNames,
            bridge = bridge
        )
    }

    private fun loadAuthorAliasMap(): JSONObject {
        val raw = getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
            .getString("dc_author_aliases", "").orEmpty()
        return try {
            if (raw.isNotBlank()) JSONObject(raw) else JSONObject()
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun saveAuthorAlias(qqUid: String, name: String, mappedTag: String) {
        if (mappedTag.isBlank()) return
        val map = loadAuthorAliasMap()
        if (qqUid.isNotBlank()) map.put("qq:$qqUid", mappedTag)
        if (name.isNotBlank()) map.put("name:${name.lowercase()}", mappedTag)
        getSharedPreferences("st_inbox_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("dc_author_aliases", map.toString())
            .apply()
    }

    private fun suggestAuthorTagPath(rawAuthor: String, qqUid: String): String {
        val clean = rawAuthor.trim()
        val uid = qqUid.trim()
        val map = loadAuthorAliasMap()
        if (uid.isNotBlank()) {
            val hit = map.optString("qq:$uid", "").trim()
            if (hit.isNotBlank()) return hit
        }
        if (clean.isNotBlank()) {
            val hit = map.optString("name:${clean.lowercase()}", "").trim()
            if (hit.isNotBlank()) return hit
        }
        if (clean.isEmpty()) return ""
        val cm = CategoryManager.getInstance(this)
        val themeMatch = cm.resolveTagPath(CategoryManager.SCOPE_THEMES, clean)
        if (themeMatch.contains('/')) return themeMatch
        val charMatch = cm.resolveTagPath(CategoryManager.SCOPE_CHARACTERS, clean)
        if (charMatch.contains('/')) return charMatch
        return "作者/$clean"
    }

    private fun formatFileMeta(f: QqFileItem): String {
        val parts = mutableListOf<String>()
        val author = f.uploaderName.ifBlank { f.uploaderUid }
        if (author.isNotBlank()) parts.add(author)
        if (f.fileSize > 0L) parts.add(formatSize(f.fileSize))
        if (f.uploadTimeSec > 0L) parts.add(formatTime(f.uploadTimeSec))
        return parts.joinToString(" · ")
    }

    private fun formatSize(bytes: Long): String = when {
        bytes <= 0L -> ""
        bytes < 1024L -> "${bytes}B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1fKB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
    }

    private fun formatTime(sec: Long): String {
        if (sec <= 0L) return ""
        val nowSec = System.currentTimeMillis() / 1000L
        val diff = (nowSec - sec).coerceAtLeast(0L)
        return when {
            diff < 60L -> "刚刚"
            diff < 3600L -> "${diff / 60L}分钟前"
            diff < 86400L -> "${diff / 3600L}小时前"
            diff < 7L * 86400L -> "${diff / 86400L}天前"
            else -> SimpleDateFormat("MM-dd", Locale.getDefault()).format(Date(sec * 1000L))
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private fun normalizeName(raw: String): String {
            return raw.trim()
                .substringAfterLast('/')
                .substringBeforeLast('.')
                .lowercase()
                .replace(Regex("""[\s_\-]+"""), "")
        }
    }
}
