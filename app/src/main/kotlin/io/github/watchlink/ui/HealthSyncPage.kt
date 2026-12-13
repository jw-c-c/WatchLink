package io.github.watchlink.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.watchlink.healthsync.PanelLayout
import io.github.watchlink.healthsync.HealthSyncConfig
import io.github.watchlink.healthsync.HealthSyncControl
import io.github.watchlink.setup.ModuleScope

internal fun LazyListScope.healthSyncPage(
    state: WatchLinkUiState,
    onRefresh: () -> Unit,
) {
    item("health-sync-body") {
        HealthSyncContent(state = state, onRefresh = onRefresh)
    }
}

@Composable
private fun HealthSyncContent(
    state: WatchLinkUiState,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val scope = state.scope
    val settings = scope?.settings()
    val ohealthInstalled = state.checks?.ohealthInstalled ?: remember(context) {
        HealthSyncConfig.installed(context)
    }
    val remoteReady = scope?.remotePrefsSupported() == true
    val ohealthGranted = scope?.ohealthGranted() == true

    var overrides by remember(settings) { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    fun checked(key: String): Boolean =
        overrides[key] ?: settings?.toggle(key) ?: (key == HealthSyncConfig.CLOUD && HealthSyncConfig.CLOUD_DEFAULT)

    val masterEnabled = overrides[HealthSyncConfig.ENABLED] ?: state.effectiveHealthSyncEnabled
    val deviceEnabled = checked(HealthSyncConfig.DEVICE)
    val nativePanelEnabled = checked(HealthSyncConfig.NATIVE_PANEL)
    val myDevicesCardEnabled = scope?.remoteMyDevicesCardEnabled() == true

    val needsScope = (masterEnabled || deviceEnabled || nativePanelEnabled) && ohealthInstalled &&
        scope?.frameworkConnected() == true && !ohealthGranted

    var saving by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    var saveNotice by remember { mutableStateOf<String?>(null) }

    var lastSyncRaw by remember { mutableStateOf<String?>(null) }
    var showSyncDetail by remember { mutableStateOf(false) }

    var showDiagnostics by remember { mutableStateOf(false) }
    var probingHuawei by remember { mutableStateOf(false) }
    var probingOHealth by remember { mutableStateOf(false) }
    var readingStatus by remember { mutableStateOf(false) }
    var huaweiProbeText by remember { mutableStateOf<String?>(null) }
    var ohealthProbeText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(masterEnabled, ohealthInstalled, ohealthGranted) {
        if (masterEnabled && ohealthInstalled && !needsScope && lastSyncRaw == null) {
            HealthSyncControl.request(context, HealthSyncConfig.OHEALTH, "status") { reply ->
                if (!reply.startsWith("宿主未响应") && !reply.startsWith("未安装")) {
                    lastSyncRaw = reply
                }
            }
        }
    }

    fun saveToggle(key: String, value: Boolean) {
        if (!ohealthInstalled || saving) return
        saving = true
        saveNotice = null
        ModuleScope.writeHealthSyncSwitch(key, value) { ok ->
            if (ok) {
                overrides = overrides + (key to value)
                if (key == HealthSyncConfig.ENABLED) lastSyncRaw = null
                onRefresh()
            } else {
                saveNotice = "保存失败，请检查 LSPosed 框架连接"
            }
            saving = false
        }
    }

    fun triggerSyncNow() {
        if (!ohealthInstalled || syncing || saving) return
        syncing = true
        saveNotice = null
        HealthSyncControl.request(context, HealthSyncConfig.OHEALTH, "sync") { reply ->
            lastSyncRaw = reply
            syncing = false
        }
    }

    val canEdit = ohealthInstalled && remoteReady && !saving && !syncing
    val canToggleMaster = ohealthInstalled && remoteReady && !saving && (!syncing || masterEnabled)

    val masterSummary = when {
        !ohealthInstalled -> "未检测到 OPPO 健康"
        !remoteReady -> "请先在 LSPosed 启用模块并勾选宿主"
        masterEnabled && needsScope -> "需授权「OPPO 健康」作用域"
        masterEnabled -> "从华为运动健康单向导入，保留手机计步"
        else -> "默认关闭。仅在手动同步时导入本机，保留手机计步"
    }

    val (syncHeadline, syncDetail) = parseSyncStatus(lastSyncRaw)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        BasicComponent(
            title = "待测试功能（不稳定）",
            summary = "默认手动同步。关闭后保留已导入数据和下方选项。",
        )
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                title = "允许本地同步（实验性）",
                summary = masterSummary,
                checked = masterEnabled,
                enabled = canToggleMaster,
                onCheckedChange = { saveToggle(HealthSyncConfig.ENABLED, it) },
            )
            if (masterEnabled) {
                listOf(
                    Triple(HealthSyncConfig.AUTO, "打开 OPPO 健康主页时自动同步", "先手动同步绑定账号和手表。两端服务运行时，成功后间隔 30 分钟，默认同步近期活动、心率和睡眠"),
                    Triple(HealthSyncConfig.BACKGROUND, "在 OPPO 健康后台自动同步", "先手动同步绑定。两端服务运行时约每 15 分钟同步近期活动、心率和睡眠。系统冻结进程时会延迟，无需保持 WatchLink 运行"),
                    Triple(HealthSyncConfig.MANUAL_OXYGEN, "允许导入血氧", "实验性，含历史记录。建议先检查华为接口确认有血氧记录"),
                    Triple(HealthSyncConfig.MANUAL_STRESS, "允许导入压力", "实验性，保留华为压力分值，不转换为 OPPO 身心状态"),
                    Triple(HealthSyncConfig.AUTO_OXYGEN, "自动同步血氧", "需允许导入血氧，跟随主页或后台自动同步"),
                    Triple(HealthSyncConfig.AUTO_STRESS, "自动同步压力", "需允许导入压力，跟随主页或后台自动同步"),
                ).forEach { (key, label, help) ->
                    HorizontalDivider()
                    val allowed = when (key) {
                        HealthSyncConfig.AUTO_OXYGEN -> checked(HealthSyncConfig.MANUAL_OXYGEN)
                        HealthSyncConfig.AUTO_STRESS -> checked(HealthSyncConfig.MANUAL_STRESS)
                        else -> true
                    }
                    SwitchRow(title = label, summary = help, checked = checked(key),
                        enabled = allowed && canEdit && !syncing, onCheckedChange = { saveToggle(key, it) })
                }
            }
            ExpandableSection(visible = saveNotice != null) {
                saveNotice?.let { err ->
                    HorizontalDivider()
                    Text(
                        text = err,
                        fontSize = 12.sp,
                        color = InterfaceColors.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    )
                }
            }
            ExpandableSection(visible = needsScope) {
                HorizontalDivider()
                if (scope?.requestPending() == true) {
                    BasicComponent(
                        title = "等待 LSPosed 授权",
                        summary = "请在弹窗中同意「OPPO 健康」",
                    )
                } else {
                    Menu(
                        title = "申请 OPPO 健康作用域",
                        summary = "授权并重启 OPPO 健康后生效",
                    ) {
                        ModuleScope.requestHealthSync(context)
                    }
                }
            }
            ExpandableSection(visible = masterEnabled && ohealthInstalled && !needsScope) {
                HorizontalDivider()
                val actionSummary = when {
                    syncing -> "正在同步，请保持两端健康应用在后台运行…"
                    syncHeadline != null -> if (syncDetail != null) {
                        "$syncHeadline · 点击${if (showSyncDetail) "收起" else "展开"}详情"
                    } else {
                        syncHeadline
                    }
                    else -> "手动将最新数据同步至 OPPO 健康"
                }
                BasicComponent(
                    title = "立即同步",
                    summary = actionSummary,
                    onClick = if (syncDetail != null) {
                        { showSyncDetail = !showSyncDetail }
                    } else null,
                    endActions = {
                        TextButton(
                            text = if (syncing) "同步中…" else "同步",
                            onClick = ::triggerSyncNow,
                            enabled = !syncing && !saving,
                        )
                    },
                )
                ExpandableSection(visible = showSyncDetail && !syncDetail.isNullOrBlank()) {
                    syncDetail?.let { detail ->
                        Text(
                            text = detail,
                            fontSize = 12.sp,
                            color = InterfaceColors.onSurfaceVariantSummary,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        )
                    }
                }
            }
        }

        SectionTitle("OPPO 健康集成")
        Card(Modifier.fillMaxWidth()) {
            SwitchRow(
                title = "设备页显示华为手表",
                summary = "在 OPPO 健康设备页展示手表外观、电量与快捷入口",
                checked = deviceEnabled,
                enabled = ohealthInstalled && canEdit,
                onCheckedChange = { saveToggle(HealthSyncConfig.DEVICE, it) },
            )
            HorizontalDivider()
            SwitchRow(
                title = "设备空间使用 OPPO 健康手表面板",
                summary = when {
                    !ohealthInstalled -> "未检测到 OPPO 健康"
                    !myDevicesCardEnabled -> "卡片未启用。请到 WatchLink → 设备空间 → 开启「显示手表设备卡片」"
                    nativePanelEnabled -> "点击控制中心或设备空间卡片时，打开 OPPO 健康手表面板（可能全屏）"
                    else -> "点击控制中心或设备空间卡片时，改用 OPPO 健康手表面板（可能全屏）"
                },
                checked = nativePanelEnabled,
                enabled = ohealthInstalled && canEdit,
                onCheckedChange = { saveToggle(HealthSyncConfig.NATIVE_PANEL, it) },
            )
        }

        if (nativePanelEnabled) {
            SectionTitle("磁贴面板 · 卡片显示与排序")
            val savedScale = PanelLayout.scale(settings?.integer(PanelLayout.SCALE) ?: PanelLayout.DEFAULT_SCALE)
            var scale by remember(savedScale) { mutableStateOf(savedScale) }
            fun saveScale(next: Int) {
                if (saving || !canEdit) return
                saving = true
                saveNotice = null
                ModuleScope.writePanelScale(next) { ok ->
                    if (ok) {
                        scale = next
                        onRefresh()
                    } else saveNotice = "卡片大小保存失败"
                    saving = false
                }
            }
            Card(Modifier.fillMaxWidth()) {
                BasicComponent(title = "健康方卡大小  $scale%", summary = "每次调整 5%，重新打开磁贴生效")
                BasicComponent(title = "80% – 120%", endActions = {
                    TextButton("缩小", { saveScale(scale - PanelLayout.STEP) },
                        enabled = canEdit && scale > PanelLayout.MIN_SCALE)
                    TextButton("默认", { saveScale(PanelLayout.DEFAULT_SCALE) },
                        enabled = canEdit && scale != PanelLayout.DEFAULT_SCALE)
                    TextButton("放大", { saveScale(scale + PanelLayout.STEP) },
                        enabled = canEdit && scale < PanelLayout.MAX_SCALE)
                })
            }
            var layout by remember(settings) { mutableStateOf(PanelLayout.parse(settings?.string(PanelLayout.PREF))) }
            fun saveLayout(next: List<PanelLayout>) {
                if (saving) return
                saving = true
                ModuleScope.writePanelLayout(next.joinToString(",") { it.encode() }) { ok ->
                    if (ok) {
                        layout = next
                        onRefresh()
                    } else saveNotice = "卡片布局保存失败"
                    saving = false
                }
            }
            Card(Modifier.fillMaxWidth()) {
                layout.forEachIndexed { i, card ->
                    if (i > 0) HorizontalDivider()
                    BasicComponent(title = card.title(), endActions = {
                        TextButton("上移", { saveLayout(layout.toMutableList().apply {
                            java.util.Collections.swap(this, i, i - 1)
                        }) }, enabled = canEdit && i > 0)
                        TextButton("下移", { saveLayout(layout.toMutableList().apply {
                            java.util.Collections.swap(this, i, i + 1)
                        }) }, enabled = canEdit && i < layout.lastIndex)
                        TextButton(if (card.visible()) "已显示" else "已隐藏", {
                            saveLayout(layout.toMutableList().apply {
                                this[i] = PanelLayout(card.key(), card.title(), !card.visible())
                            })
                        }, enabled = canEdit)
                    })
                }
            }
        }

        SectionTitle("排障工具")
        Card(Modifier.fillMaxWidth()) {
            BasicComponent(
                title = "接口检查与作用域",
                summary = if (ohealthInstalled) "同步异常时检查两端应用接口或刷新状态" else "未检测到 OPPO 健康",
                onClick = if (ohealthInstalled) ({ showDiagnostics = !showDiagnostics }) else null,
                endActions = {
                    Text(
                        text = if (showDiagnostics) "收起" else "展开",
                        fontSize = 13.sp,
                        color = InterfaceColors.onSurfaceVariantSummary,
                    )
                },
            )
            ExpandableSection(visible = ohealthInstalled && showDiagnostics) {
                HorizontalDivider()
                BasicComponent(
                    title = "检查华为运动健康接口",
                    summary = huaweiProbeText ?: "检测华为运动健康数据读取状态",
                    endActions = {
                        TextButton(
                            text = if (probingHuawei) "检查中…" else "检查",
                            enabled = ohealthInstalled && !probingHuawei && !syncing,
                            onClick = {
                                probingHuawei = true
                                huaweiProbeText = "正在检查…"
                                HealthSyncControl.request(context, HealthSyncConfig.HUAWEI, "probe") { reply ->
                                    huaweiProbeText = reply
                                    probingHuawei = false
                                }
                            },
                        )
                    },
                )
                HorizontalDivider()
                BasicComponent(
                    title = "检查 OPPO 健康接口",
                    summary = ohealthProbeText ?: "只读检查当前账号的睡眠分期和每日汇总",
                    endActions = {
                        TextButton(
                            text = if (probingOHealth) "检查中…" else "检查",
                            enabled = ohealthInstalled && !probingOHealth && !syncing,
                            onClick = {
                                probingOHealth = true
                                ohealthProbeText = "正在检查…"
                                HealthSyncControl.request(context, HealthSyncConfig.OHEALTH, "probe") { reply ->
                                    ohealthProbeText = reply
                                    probingOHealth = false
                                }
                            },
                        )
                    },
                )
                HorizontalDivider()
                BasicComponent(
                    title = "查看最近同步结果",
                    summary = syncHeadline ?: "读取 OPPO 健康保存的上次同步摘要",
                    endActions = {
                        TextButton(
                            text = if (readingStatus) "读取中…" else "读取",
                            enabled = ohealthInstalled && !readingStatus && !syncing,
                            onClick = {
                                readingStatus = true
                                HealthSyncControl.request(context, HealthSyncConfig.OHEALTH, "status") { reply ->
                                    lastSyncRaw = reply
                                    readingStatus = false
                                }
                            },
                        )
                    },
                )
                ExpandableSection(visible = !syncDetail.isNullOrBlank()) {
                    syncDetail?.let { detail ->
                        Text(
                            text = detail,
                            fontSize = 12.sp,
                            color = InterfaceColors.onSurfaceVariantSummary,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        )
                    }
                }
                HorizontalDivider()
                Menu(
                    title = "申请 OPPO 健康作用域",
                    summary = when {
                        scope?.requestPending() == true -> "等待 LSPosed 授权…"
                        ohealthGranted -> "已授权，若异常可重新申请或重启 OPPO 健康"
                        else -> "向 LSPosed 申请「OPPO 健康」作用域"
                    },
                ) {
                    if (scope?.requestPending() != true) {
                        ModuleScope.requestHealthSync(context)
                    }
                }
            }
        }
    }
}

internal fun parseSyncStatus(raw: String?): Pair<String?, String?> {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null to null
    val parts = trimmed.split('\n', limit = 2)
    val first = parts[0].trim()
    val rest = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    val match = Regex("^同步窗口：完成 (\\d+)，内容未变 (\\d+)，未完成 (\\d+)$").matchEntire(first)
    val headline = if (match != null) {
        val changed = match.groupValues[1].toInt()
        val unchanged = match.groupValues[2].toInt()
        val failed = match.groupValues[3].toInt()
        buildString {
            append("最近同步：完成 ").append(changed).append("，未变 ").append(unchanged)
            if (failed > 0) append("，未完成 ").append(failed)
        }
    } else {
        first
    }
    return headline to rest
}
