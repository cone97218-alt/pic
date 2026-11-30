package com.stvault.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.stvault.app.R
import com.stvault.app.core.LanUploadEvent
import com.stvault.app.core.LanUploadServer

class LanUploadActivity : AppCompatActivity() {

    private var server: LanUploadServer? = null
    private val events = mutableListOf<LanUploadEvent>()
    private var importedCount = 0
    private var duplicateCount = 0
    private var skippedCount = 0

    private lateinit var tvStatus: TextView
    private lateinit var tvPrimaryUrl: TextView
    private lateinit var tvAltUrls: TextView
    private lateinit var btnCopy: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvEmptyHint: TextView
    private lateinit var recycler: RecyclerView
    private lateinit var adapter: RecyclerView.Adapter<RecyclerView.ViewHolder>

    private var currentPrimaryUrl: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        startServer()
    }

    override fun onDestroy() {
        server?.stop()
        server = null
        super.onDestroy()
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
            setPadding(dp(8), dp(8), dp(12), dp(8))
        }
        val btnBack = TextView(this).apply {
            text = "‹"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(R.color.text_primary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setOnClickListener { finish() }
        }
        val tvTitle = TextView(this).apply {
            text = "电脑传文件（局域网）"
            textSize = 15.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
            }
        }
        val btnRefresh = TextView(this).apply {
            text = "刷新地址"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(R.color.text_primary))
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(col(R.color.surface_2))
                setStroke(dp(1), col(R.color.border))
            }
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { refreshAddresses() }
        }
        topBar.addView(btnBack)
        topBar.addView(tvTitle)
        topBar.addView(btnRefresh)
        root.addView(topBar)

        root.addView(View(this).apply {
            setBackgroundColor(col(R.color.border))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
        })

        // Address Card
        val addrCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(col(R.color.surface))
                setStroke(dp(1), col(R.color.border))
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(14), dp(14), dp(14), dp(10)) }
        }

        tvStatus = TextView(this).apply {
            text = "正在启动局域网接收服务..."
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(R.color.text_muted))
        }
        addrCard.addView(tvStatus)

        val urlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(6))
        }
        tvPrimaryUrl = TextView(this).apply {
            text = "http://..."
            textSize = 17f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(col(R.color.text_primary))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnCopy = TextView(this).apply {
            text = "复制地址"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(col(R.color.on_accent))
            background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(col(R.color.accent))
            }
            setPadding(dp(11), dp(7), dp(11), dp(7))
            setOnClickListener {
                if (currentPrimaryUrl.isNotBlank()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("lan_upload_url", currentPrimaryUrl))
                    toast("已复制：$currentPrimaryUrl")
                }
            }
        }
        urlRow.addView(tvPrimaryUrl)
        urlRow.addView(btnCopy)
        addrCard.addView(urlRow)

        tvAltUrls = TextView(this).apply {
            textSize = 11.5f
            setTextColor(col(R.color.text_muted))
            visibility = View.GONE
            setPadding(0, 0, 0, dp(6))
        }
        addrCard.addView(tvAltUrls)

        addrCard.addView(TextView(this).apply {
            text = "1. 确保电脑和手机连同一个 Wi-Fi\n2. 电脑 QQ 群文件勾选批量下载到本地文件夹\n3. 电脑浏览器打开上方地址，把文件或整个文件夹拖进去即可"
            textSize = 12f
            setTextColor(col(R.color.text_muted))
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(0, dp(4), 0, 0)
        })
        root.addView(addrCard)

        // Stats row
        tvStats = TextView(this).apply {
            text = "等待电脑上传文件…（保持此页面打开，退出自动关闭服务）"
            textSize = 12f
            setTextColor(col(R.color.text_muted))
            setPadding(dp(16), dp(4), dp(16), dp(8))
        }
        root.addView(tvStats)

        tvEmptyHint = TextView(this).apply {
            text = "支持 JSON 美化 / 预设 / 世界书 / 正则 / PNG 角色卡 / ZIP 压缩包\n自动识别内部真名、去重并写入分类标签"
            textSize = 12.5f
            setTextColor(col(R.color.text_muted))
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1f)
            setPadding(dp(24), dp(48), dp(24), dp(48))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(tvEmptyHint)

        // Live event RecyclerView
        recycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@LanUploadActivity)
            setPadding(dp(14), dp(2), dp(14), dp(16))
            clipToPadding = false
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val card = LinearLayout(this@LanUploadActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        cornerRadius = dp(11).toFloat()
                        setColor(col(R.color.surface_2))
                        setStroke(dp(1), col(R.color.border))
                    }
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(7) }
                }
                val topRow = LinearLayout(this@LanUploadActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val tvName = TextView(this@LanUploadActivity).apply {
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(col(R.color.text_primary))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvBadge = TextView(this@LanUploadActivity).apply {
                    textSize = 11f
                    setTypeface(null, Typeface.BOLD)
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginStart = dp(6) }
                }
                topRow.addView(tvName)
                topRow.addView(tvBadge)

                val tvDetail = TextView(this@LanUploadActivity).apply {
                    textSize = 11.5f
                    setTextColor(col(R.color.text_muted))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(3), 0, 0)
                }
                card.addView(topRow)
                card.addView(tvDetail)
                card.tag = arrayOf(tvName, tvBadge, tvDetail)
                return object : RecyclerView.ViewHolder(card) {}
            }

            override fun getItemCount(): Int = events.size

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val card = holder.itemView as LinearLayout
                @Suppress("UNCHECKED_CAST")
                val views = card.tag as Array<TextView>
                val ev = events[position]
                views[0].text = ev.fileName
                val badgeText = when (ev.status) {
                    "imported" -> "已入库"
                    "duplicate" -> "重复"
                    else -> "跳过"
                }
                views[1].text = badgeText
                val isImported = ev.status == "imported"
                views[1].setTextColor(col(if (isImported) R.color.on_accent else R.color.text_muted))
                views[1].background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(col(if (isImported) R.color.accent else R.color.surface))
                    if (!isImported) setStroke(dp(1), col(R.color.border))
                }
                val tagSuffix = if (ev.tags.isNotEmpty()) " · 标签：${ev.tags.joinToString(" ")}" else ""
                views[2].text = "${ev.detail}$tagSuffix"
            }
        }
        recycler.adapter = adapter
        root.addView(recycler)

        setContentView(root)
    }

    private fun startServer() {
        val srv = LanUploadServer(applicationContext) { ev ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (ev.status) {
                    "imported" -> importedCount++
                    "duplicate" -> duplicateCount++
                    else -> skippedCount++
                }
                events.add(0, ev)
                tvEmptyHint.visibility = View.GONE
                recycler.visibility = View.VISIBLE
                tvStats.text = "本次接收：已入库 $importedCount · 重复 $duplicateCount · 跳过 $skippedCount"
                adapter.notifyItemInserted(0)
                recycler.scrollToPosition(0)
            }
        }
        val port = srv.start()
        if (port > 0) {
            server = srv
            refreshAddresses()
        } else {
            tvStatus.text = "启动失败：端口 18920~18929 均被占用"
            tvPrimaryUrl.text = "无法启动"
            btnCopy.visibility = View.GONE
        }
    }

    private fun refreshAddresses() {
        val port = server?.boundPort ?: 0
        if (port <= 0) return
        val ips = LanUploadServer.detectLocalIpv4Addresses()
        if (ips.isEmpty()) {
            tvStatus.text = "未检测到 Wi-Fi 局域网 IP，请先连接 Wi-Fi 后点「刷新地址」"
            tvPrimaryUrl.text = "未连接 Wi-Fi"
            currentPrimaryUrl = ""
            tvAltUrls.visibility = View.GONE
            return
        }
        val primary = ips.first()
        currentPrimaryUrl = "http://${primary.second}:$port"
        tvStatus.text = "● 服务运行中（${primary.first}）· 请在电脑浏览器打开下方地址"
        tvPrimaryUrl.text = currentPrimaryUrl
        if (ips.size > 1) {
            tvAltUrls.visibility = View.VISIBLE
            tvAltUrls.text = "备用地址：" + ips.drop(1).joinToString("  |  ") { (lbl, ip) ->
                "$lbl http://$ip:$port"
            }
        } else {
            tvAltUrls.visibility = View.GONE
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
