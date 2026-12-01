package com.stvault.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.stvault.app.R
import com.stvault.app.core.CloudBackupManager
import com.stvault.app.core.CloudBackupWorker
import com.stvault.app.databinding.ActivityCloudBackupBinding
import com.stvault.app.service.CloudBackupService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CloudBackupActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCloudBackupBinding
    private lateinit var mgr: CloudBackupManager
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCloudBackupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        mgr = CloudBackupManager.getInstance(this)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnTokenGuide.setOnClickListener { showTokenGuideSheet() }

        loadConfigToUi()
        refreshOverviewAndLogs()
        loadLocalStatsAsync()

        binding.btnVerifyRepo.setOnClickListener { verifyAndConnect() }
        binding.btnBackupNow.setOnClickListener { triggerManualBackup() }
        binding.btnRestore.setOnClickListener { openRestoreFlow() }
        binding.btnCancelSync.setOnClickListener {
            mgr.cancelCurrentTask()
            toast("正在取消当前云端任务...")
        }

        // Observe global sync progress (covers both manual triggers and background scheduled worker)
        lifecycleScope.launch {
            var wasRunning = false
            mgr.progressFlow.collectLatest { p ->
                if (p.isRunning) {
                    wasRunning = true
                    setBusyState(true, p.stage, p.current, p.total, p.detail, showCancel = true)
                } else if (wasRunning) {
                    wasRunning = false
                    setBusyState(false)
                    refreshOverviewAndLogs()
                    loadLocalStatsAsync()
                }
            }
        }

        binding.rgAutoInterval.setOnCheckedChangeListener { _, checkedId ->
            val hours = when (checkedId) {
                R.id.rbInterval6h -> CloudBackupManager.INTERVAL_6H
                R.id.rbInterval12h -> CloudBackupManager.INTERVAL_12H
                R.id.rbInterval24h -> CloudBackupManager.INTERVAL_24H
                else -> CloudBackupManager.INTERVAL_OFF
            }
            mgr.saveConfig(autoIntervalHours = hours)
            CloudBackupWorker.applySchedule(this)
            if (hours > 0 && !mgr.getConfig().isConfigured) {
                toast("已保存定时选项，请先在下方连接私有仓库")
            } else if (hours > 0) {
                toast("已开启定时自动存档（每 ${hours} 小时）")
            } else {
                toast("已关闭定时自动存档")
            }
        }

        binding.swWifiOnly.setOnCheckedChangeListener { _, isChecked ->
            mgr.saveConfig(wifiOnly = isChecked)
            CloudBackupWorker.applySchedule(this)
        }

        binding.swIncludeAssets.setOnCheckedChangeListener { _, isChecked ->
            mgr.saveConfig(includeAssetsCache = isChecked)
            loadLocalStatsAsync()
        }
    }

    private fun loadConfigToUi() {
        val cfg = mgr.getConfig()
        binding.etGithubToken.setText(cfg.token)
        binding.etRepoName.setText(cfg.fullRepo.ifBlank { CloudBackupManager.DEFAULT_REPO_NAME })

        when (cfg.autoIntervalHours) {
            CloudBackupManager.INTERVAL_6H -> binding.rbInterval6h.isChecked = true
            CloudBackupManager.INTERVAL_12H -> binding.rbInterval12h.isChecked = true
            CloudBackupManager.INTERVAL_24H -> binding.rbInterval24h.isChecked = true
            else -> binding.rbIntervalOff.isChecked = true
        }
        binding.swWifiOnly.isChecked = cfg.wifiOnly
        binding.swIncludeAssets.isChecked = cfg.includeAssetsCache
    }

    private fun refreshOverviewAndLogs() {
        val cfg = mgr.getConfig()
        binding.tvRepoStatus.text = if (cfg.isConfigured && cfg.owner.isNotBlank()) {
            "已连接私有仓库：${cfg.owner}/${cfg.repo}"
        } else if (cfg.isConfigured) {
            "已填写配置：${cfg.repo}（点击下方「测试并连接」）"
        } else {
            "尚未连接 GitHub 私有仓库"
        }

        val lastAt = mgr.getLastSyncAt()
        val lastSummary = mgr.getLastSyncSummary()
        binding.tvLastSync.text = if (lastAt > 0L) {
            "最近同步：${formatTime(lastAt)} · $lastSummary"
        } else {
            "暂无同步记录"
        }

        val logs = mgr.getSyncLogs()
        if (logs.isEmpty()) {
            binding.tvSyncLogs.text = "暂无记录"
        } else {
            val sb = StringBuilder()
            for ((idx, entry) in logs.take(8).withIndex()) {
                if (idx > 0) sb.append('\n')
                val icon = if (entry.success) "✓" else "✕"
                sb.append("$icon ${formatShortTime(entry.timestampMs)} [${entry.trigger}] ${entry.summary}")
            }
            binding.tvSyncLogs.text = sb.toString()
        }
    }

    private fun loadLocalStatsAsync() {
        lifecycleScope.launch {
            val stats = withContext(Dispatchers.IO) { mgr.computeLocalStats() }
            val includeAssets = mgr.getConfig().includeAssetsCache
            val pendingTotal = stats.pendingNewCount + stats.pendingModifiedCount
            val line1 = when {
                !stats.hasSyncCache -> "同步范围共 ${stats.fileCount} 个文件（${CloudBackupManager.formatBytes(stats.totalBytes)}）"
                pendingTotal == 0 -> "云端已是最新（0 个待上传） · 范围共 ${stats.fileCount} 个文件"
                else -> "待上传：新增 ${stats.pendingNewCount} · 修改 ${stats.pendingModifiedCount}（${CloudBackupManager.formatBytes(stats.pendingBytes)}）"
            }
            val line2 = if (includeAssets) {
                "核心 ${stats.coreCount} 个 + 图床缓存 ${stats.assetsCacheCount} 个（共 ${CloudBackupManager.formatBytes(stats.totalBytes)}）"
            } else {
                "核心 ${stats.coreCount} 个（${CloudBackupManager.formatBytes(stats.coreBytes)}） · 已跳过图床缓存 ${stats.assetsCacheCount} 个"
            }
            binding.tvLocalStats.text = "$line1\n$line2"
        }
    }

    private fun setBusyState(
        active: Boolean,
        stage: String = "",
        current: Int = 0,
        total: Int = 0,
        detail: String = "",
        showCancel: Boolean = false
    ) {
        busy = active
        if (active) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        binding.btnBackupNow.isEnabled = !active
        binding.btnRestore.isEnabled = !active
        binding.btnVerifyRepo.isEnabled = !active
        binding.layoutProgress.visibility = if (active) View.VISIBLE else View.GONE
        binding.btnCancelSync.visibility = if (active && showCancel) View.VISIBLE else View.GONE
        if (active) {
            binding.tvProgressStage.text = if (total > 0) "$stage ($current/$total)" else stage
            binding.pbSync.isIndeterminate = total <= 0
            if (total > 0) {
                binding.pbSync.max = total
                binding.pbSync.progress = current
            }
            binding.tvProgressDetail.text = detail
        }
    }

    private fun verifyAndConnect() {
        if (busy) return
        val token = binding.etGithubToken.text?.toString().orEmpty().trim()
        val repoInput = binding.etRepoName.text?.toString().orEmpty().trim()
            .ifEmpty { CloudBackupManager.DEFAULT_REPO_NAME }

        setBusyState(true, "正在验证 Token 并检查私有仓库...")
        lifecycleScope.launch {
            val (ok, msg) = withContext(Dispatchers.IO) {
                mgr.verifyAndEnsurePrivateRepo(token, repoInput)
            }
            setBusyState(false)
            if (ok) {
                val cfg = mgr.getConfig()
                binding.etRepoName.setText(cfg.fullRepo)
                CloudBackupWorker.applySchedule(this@CloudBackupActivity)
                refreshOverviewAndLogs()
            }
            toast(msg)
        }
    }

    private fun triggerManualBackup() {
        if (busy) return
        val cfg = mgr.getConfig()
        if (!cfg.isConfigured) {
            toast("请先在下方填写 GitHub Token 并点击「测试并连接」")
            return
        }

        setBusyState(true, "正在启动后台 4 线程存档...", showCancel = true)
        CloudBackupService.startBackup(this, trigger = "手动存档")
        toast("已开始后台上传，可放心切回桌面或离开本页")
    }

    private fun openRestoreFlow() {
        if (busy) return
        val cfg = mgr.getConfig()
        if (!cfg.isConfigured || cfg.owner.isBlank()) {
            toast("请先连接已有的 GitHub 私有仓库")
            return
        }

        setBusyState(true, "正在拉取历史存档列表...")
        lifecycleScope.launch {
            val (commits, err) = withContext(Dispatchers.IO) { mgr.listHistory(20) }
            setBusyState(false)
            if (err != null) {
                toast(err)
                return@launch
            }
            if (commits.isEmpty()) {
                toast("云端仓库还没有任何存档记录")
                return@launch
            }

            val items = commits.mapIndexed { idx, c ->
                val tag = if (idx == 0) "（最新）" else ""
                PickerItem(
                    id = c.sha,
                    title = "${c.message.ifBlank { c.shortSha }}$tag",
                    subtitle = "${formatTime(c.timestampMs)} · #${c.shortSha}"
                )
            }
            VaultSheets.searchablePicker(
                ctx = this@CloudBackupActivity,
                title = "选择要恢复的云端存档",
                items = items,
                searchHint = "搜索时间或存档说明..."
            ) { picked ->
                chooseRestoreMode(picked.id, picked.title)
            }
        }
    }

    private fun chooseRestoreMode(commitSha: String, commitLabel: String) {
        VaultSheets.actionList(
            ctx = this,
            title = "恢复方式 · $commitLabel",
            actions = listOf(
                SheetAction(
                    label = "按名称单条找回",
                    subtitle = "搜索该存档中的美化、角色卡、世界书、预设、组件或背景图，单独找回 1 个"
                ) {
                    openSingleItemRestorePicker(commitSha)
                },
                SheetAction(
                    label = "智能合并恢复（推荐）",
                    subtitle = "仅下载本地缺失或有变化的文件，保留你本地新囤的资源"
                ) {
                    runRestore(commitSha, fullOverwrite = false)
                },
                SheetAction(
                    label = "完全覆盖还原",
                    subtitle = "将本地库还原到与该云端存档完全一致（清理多余本地文件）",
                    destructive = true
                ) {
                    VaultSheets.confirm(
                        ctx = this,
                        title = "确认完全覆盖还原？",
                        message = "本地未包含在该存档中的文件将被清理。相同文件会自动跳过下载。",
                        confirmText = "开始还原",
                        destructive = true
                    ) {
                        runRestore(commitSha, fullOverwrite = true)
                    }
                }
            )
        )
    }

    private fun openSingleItemRestorePicker(commitSha: String) {
        if (busy) return
        setBusyState(true, "正在读取该存档目录索引...")
        lifecycleScope.launch {
            val (entries, err) = withContext(Dispatchers.IO) { mgr.listSnapshotEntries(commitSha) }
            setBusyState(false)
            if (err != null) {
                toast(err)
                return@launch
            }
            if (entries.isEmpty()) {
                toast("该存档中未找到可单独找回的资源索引")
                return@launch
            }

            // Group by module first so even 10,000+ entries stay instant and effortless to browse
            val grouped = entries.groupBy { it.module }
            val moduleOrder = listOf(
                "themes" to "美化主题",
                "characters" to "角色卡",
                "worldbooks" to "世界书",
                "presets" to "预设",
                "components" to "样式组件 / 正则",
                "backgrounds" to "背景图"
            )
            val actions = mutableListOf<SheetAction>()
            actions.add(
                SheetAction(
                    label = "全部资源（${entries.size}）",
                    subtitle = "在所有模块中直接按名称搜索"
                ) {
                    showFilteredSingleRestoreSearch("全部资源", entries)
                }
            )
            for ((modKey, modTitle) in moduleOrder) {
                val list = grouped[modKey].orEmpty()
                if (list.isNotEmpty()) {
                    actions.add(
                        SheetAction(
                            label = "$modTitle（${list.size}）",
                            subtitle = "仅搜索该模块下的历史资源"
                        ) {
                            showFilteredSingleRestoreSearch(modTitle, list)
                        }
                    )
                }
            }
            VaultSheets.actionList(
                ctx = this@CloudBackupActivity,
                title = "按模块查找要找回的资源",
                actions = actions
            )
        }
    }

    private fun showFilteredSingleRestoreSearch(
        title: String,
        entries: List<CloudBackupManager.SnapshotItem>
    ) {
        val byKey = LinkedHashMap<String, CloudBackupManager.SnapshotItem>()
        val pickerItems = entries.mapIndexed { idx, e ->
            val k = "$idx:${e.repoPath}"
            byKey[k] = e
            PickerItem(
                id = k,
                title = e.name,
                subtitle = "${e.subtitle} · ${e.fileName}"
            )
        }
        VaultSheets.searchablePicker(
            ctx = this,
            title = "$title（${entries.size}）",
            items = pickerItems,
            searchHint = "输入关键词即时筛选..."
        ) { picked ->
            val target = byKey[picked.id] ?: return@searchablePicker
            VaultSheets.confirm(
                ctx = this,
                title = "找回「${target.name}」？",
                message = "将从云端单独下载该 [${target.moduleLabel}] 文件并重新导入本地酒馆匣，不影响其他资源。",
                confirmText = "立即找回"
            ) {
                setBusyState(true, "正在下载并找回「${target.name}」...")
                lifecycleScope.launch {
                    val (_, msg) = withContext(Dispatchers.IO) { mgr.restoreSingleItem(target) }
                    setBusyState(false)
                    refreshOverviewAndLogs()
                    loadLocalStatsAsync()
                    toast(msg)
                }
            }
        }
    }

    private fun runRestore(commitSha: String, fullOverwrite: Boolean) {
        if (busy) return
        setBusyState(true, "正在启动后台 4 线程恢复...", showCancel = true)
        CloudBackupService.startRestore(this, commitSha, fullOverwrite)
        toast("已开始后台恢复，可放心切回桌面或离开本页")
    }

    private fun showTokenGuideSheet() {
        VaultSheets.confirm(
            ctx = this,
            title = "3 步获取 GitHub Token",
            message = "1. 打开 GitHub → Settings → Developer settings → Personal access tokens → Tokens (classic)\n\n" +
                "2. 点击 Generate new token (classic)，勾选「repo」权限，有效期建议选 No expiration，生成后复制 ghp_ 开头的 Token\n\n" +
                "3. 粘贴回本页并点「测试并连接」，App 会自动帮你创建一个私密仓库（仅你本人可见）",
            confirmText = "去 GitHub 生成",
            cancelText = "知道了"
        ) {
            try {
                startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/settings/tokens/new?scopes=repo&description=STThemeVault-CloudBackup")
                    )
                )
            } catch (_: Exception) {
                toast("无法打开浏览器，请手动访问 github.com/settings/tokens")
            }
        }
    }

    private fun formatTime(ms: Long): String {
        if (ms <= 0L) return "未知时间"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
    }

    private fun formatShortTime(ms: Long): String {
        if (ms <= 0L) return "--"
        return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        fun open(context: Context) {
            context.startActivity(Intent(context, CloudBackupActivity::class.java))
        }
    }
}
