package com.stvault.app.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.stvault.app.core.BackgroundRecord
import com.stvault.app.core.BackgroundRepository

/**
 * Full-screen high-resolution background image viewer with horizontal swipe paging,
 * tap-to-toggle chrome, and quick bottom actions (Bind Theme / Push to Tavern / More).
 */
object BackgroundViewerDialog {

    fun show(
        ctx: Context,
        bgRepo: BackgroundRepository,
        items: List<BackgroundRecord>,
        initialIndex: Int,
        isInstalled: (BackgroundRecord) -> Boolean,
        onBindTheme: (BackgroundRecord, () -> Unit) -> Unit,
        onPushToTavern: (BackgroundRecord) -> Unit,
        onMoreActions: (BackgroundRecord, () -> Unit) -> Unit
    ) {
        if (items.isEmpty()) return
        val startIdx = initialIndex.coerceIn(0, items.lastIndex)
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val dialog = Dialog(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            statusBarColor = Color.BLACK
            navigationBarColor = Color.BLACK
        }

        val root = FrameLayout(ctx).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        var currentIndex = startIdx
        var chromeVisible = true

        // Top overlay bar
        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(12), dp(14))
            setBackgroundColor(Color.parseColor("#99000000"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tvTitle = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val tvSub = TextView(ctx).apply {
            setTextColor(Color.parseColor("#CCCCCC"))
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(tvTitle)
        titleCol.addView(tvSub)

        val btnClose = TextView(ctx).apply {
            text = "关闭"
            setTextColor(Color.WHITE)
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#33FFFFFF"))
            }
            setOnClickListener { dialog.dismiss() }
        }
        topBar.addView(titleCol)
        topBar.addView(btnClose)

        // Bottom quick-action bar
        val bottomBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(18))
            setBackgroundColor(Color.parseColor("#B3000000"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        fun makeActionPill(label: String): TextView = TextView(ctx).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.parseColor("#2BFFFFFF"))
                setStroke(dp(1), Color.parseColor("#3DFFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(5)
                marginEnd = dp(5)
            }
        }

        val btnBind = makeActionPill("绑美化")
        val btnPush = makeActionPill("装入酒馆")
        val btnMore = makeActionPill("更多")
        bottomBar.addView(btnBind)
        bottomBar.addView(btnPush)
        bottomBar.addView(btnMore)

        fun currentRecord(): BackgroundRecord =
            bgRepo.getById(items[currentIndex].id) ?: items[currentIndex]

        fun refreshChrome() {
            val rec = currentRecord()
            tvTitle.text = rec.name
            val sizeStr = if (rec.fileSize >= 1024 * 1024) {
                String.format("%.2f MB", rec.fileSize / (1024.0 * 1024.0))
            } else {
                "${(rec.fileSize / 1024).coerceAtLeast(1)} KB"
            }
            val installedTag = if (isInstalled(rec)) " · 已装" else ""
            tvSub.text = "${currentIndex + 1}/${items.size} · $sizeStr$installedTag"

            val boundCnt = bgRepo.countThemesBoundTo(rec.id)
            btnBind.text = if (boundCnt > 0) "绑美化 ($boundCnt)" else "绑美化"
            btnPush.text = if (isInstalled(rec)) "重推酒馆" else "装入酒馆"
        }

        // Full-screen horizontal swipe pager
        val rv = RecyclerView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            layoutManager = LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
        }
        val snapHelper = PagerSnapHelper()
        snapHelper.attachToRecyclerView(rv)

        class PageVH(val iv: ImageView) : RecyclerView.ViewHolder(iv)
        rv.adapter = object : RecyclerView.Adapter<PageVH>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageVH {
                val iv = ImageView(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setOnClickListener {
                        chromeVisible = !chromeVisible
                        val vis = if (chromeVisible) View.VISIBLE else View.GONE
                        topBar.visibility = vis
                        bottomBar.visibility = vis
                    }
                }
                return PageVH(iv)
            }

            override fun onBindViewHolder(holder: PageVH, position: Int) {
                val rec = items[position]
                val file = bgRepo.getFile(rec)
                Glide.with(holder.iv)
                    .load(file)
                    .fitCenter()
                    .into(holder.iv)
            }

            override fun getItemCount(): Int = items.size
        }

        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                    val snapView = snapHelper.findSnapView(lm) ?: return
                    val pos = lm.getPosition(snapView)
                    if (pos in items.indices && pos != currentIndex) {
                        currentIndex = pos
                        refreshChrome()
                    }
                }
            }
        })

        btnBind.setOnClickListener {
            onBindTheme(currentRecord()) { refreshChrome() }
        }
        btnPush.setOnClickListener {
            onPushToTavern(currentRecord())
        }
        btnMore.setOnClickListener {
            onMoreActions(currentRecord()) {
                if (bgRepo.getById(items[currentIndex].id) == null) {
                    dialog.dismiss()
                } else {
                    refreshChrome()
                }
            }
        }

        root.addView(rv)
        root.addView(topBar)
        root.addView(bottomBar)
        dialog.setContentView(root)
        rv.scrollToPosition(startIdx)
        refreshChrome()
        dialog.show()
    }
}
