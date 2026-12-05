package com.meowmorize.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.meowmorize.core.domain.repository.SyncDefaults
import com.meowmorize.core.domain.repository.SyncPeer
import com.meowmorize.core.domain.repository.SyncProgress
import com.meowmorize.core.domain.repository.SyncRepository
import com.meowmorize.core.domain.repository.SyncSummary
import com.meowmorize.core.domain.usecase.PrepareTodayPlanUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 当前这一台设备在同步里扮演的角色。 */
enum class SyncMode { IDLE, HOST, CLIENT }

data class LanSyncUiState(
    val mode: SyncMode = SyncMode.IDLE,
    /** 主机模式下展示给对方的 6 位 PIN。 */
    val pin: String = "",
    /** 本机局域网地址，供「对方搜不到时手动输入」使用。 */
    val localAddress: String? = null,
    val peers: List<SyncPeer> = emptyList(),
    val scanning: Boolean = false,
    /** 至少搜过一次（用于区分「还没搜」和「搜了但没有」）。 */
    val scannedOnce: Boolean = false,
    val status: String = "",
    /** null 表示不显示进度条（例如还在等待连接）。 */
    val progress: Float? = null,
    val summary: SyncSummary? = null,
    val error: String? = null,
    /** 选好设备、等用户输入 PIN 的那一步。 */
    val pendingPeer: SyncPeer? = null,
    val running: Boolean = false,
    /** 一次性提示（例如「同步完成」），离开待机页或再次操作时清空。 */
    val message: String? = null,
)

/**
 * 局域网同步的界面状态机。
 *
 * 这里不放任何网络细节：socket、加密、合并都在数据层，ViewModel 只负责
 * 「现在该给用户看什么」以及「失败时把原因留在屏幕上」。
 */
@HiltViewModel
class LanSyncViewModel @Inject constructor(
    private val syncRepository: SyncRepository,
    private val prepareTodayPlan: PrepareTodayPlanUseCase,
) : ViewModel() {

    private val _uiState = MutableStateFlow(LanSyncUiState())
    val uiState: StateFlow<LanSyncUiState> = _uiState.asStateFlow()

    private var session: Job? = null

    fun startHost() {
        if (_uiState.value.running) return
        val pin = generatePin()
        _uiState.update {
            it.copy(
                mode = SyncMode.HOST,
                pin = pin,
                status = "等待对方连接…",
                progress = null,
                summary = null,
                error = null,
                running = true,
            )
        }
        viewModelScope.launch {
            _uiState.update { it.copy(localAddress = runCatching { syncRepository.localAddressHint() }.getOrNull()) }
        }
        session = viewModelScope.launch {
            runSession { syncRepository.host(pin) { progress -> publish(progress) } }
        }
    }

    fun startClient() {
        if (_uiState.value.running) return
        _uiState.update {
            it.copy(
                mode = SyncMode.CLIENT,
                pin = "",
                status = "正在搜索同一 Wi-Fi 下的设备…",
                progress = null,
                summary = null,
                error = null,
                running = false,
            )
        }
        refreshPeers()
    }

    fun refreshPeers() {
        if (_uiState.value.scanning) return
        _uiState.update { it.copy(scanning = true, status = "正在搜索同一 Wi-Fi 下的设备…", error = null) }
        viewModelScope.launch {
            val peers = runCatching { syncRepository.discover() }.getOrDefault(emptyList())
            _uiState.update {
                it.copy(
                    scanning = false,
                    scannedOnce = true,
                    peers = peers,
                    status = if (peers.isEmpty()) "没有发现设备" else "发现 ${peers.size} 台设备",
                )
            }
        }
    }

    fun selectPeer(peer: SyncPeer) {
        _uiState.update { it.copy(pendingPeer = peer, error = null) }
    }

    fun dismissPeer() {
        _uiState.update { it.copy(pendingPeer = null) }
    }

    /** 输入 PIN 后开始连接。PIN 只用于本次会话，不保存。 */
    fun connect(pin: String) {
        val peer = _uiState.value.pendingPeer ?: return
        if (pin.length != PIN_LENGTH || pin.any { !it.isDigit() }) {
            _uiState.update { it.copy(error = "PIN 是 6 位数字，请对照主机屏幕") }
            return
        }
        _uiState.update {
            it.copy(
                pendingPeer = null,
                pin = pin,
                running = true,
                status = "正在连接 ${peer.name}…",
                progress = null,
                summary = null,
                error = null,
            )
        }
        session = viewModelScope.launch {
            runSession { syncRepository.join(peer, pin) { progress -> publish(progress) } }
        }
    }

    /** 手动输入 IP：UDP 广播被路由器挡住时的兜底路径。 */
    fun connectToAddress(address: String) {
        val host = address.trim()
        if (host.isEmpty()) {
            _uiState.update { it.copy(error = "请输入对方显示的 IP 地址") }
            return
        }
        selectPeer(SyncPeer(name = host, host = host, port = PORT))
    }

    fun cancel() {
        session?.cancel()
        session = null
        _uiState.update {
            LanSyncUiState(
                mode = SyncMode.IDLE,
                localAddress = it.localAddress,
                scannedOnce = it.scannedOnce,
                status = "已取消",
            )
        }
    }

    fun backToIdle() {
        session?.cancel()
        session = null
        _uiState.update {
            LanSyncUiState(
                mode = SyncMode.IDLE,
                localAddress = it.localAddress,
                scannedOnce = it.scannedOnce,
            )
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(error = null) }
    }

    // ---------- 内部 ----------

    private suspend fun runSession(block: suspend () -> SyncSummary) {
        try {
            val summary = block()
            // 同步可能带来新任务或新的到期时间，必须重排今日计划，否则「同步完却没变化」
            val replanned = runCatching { prepareTodayPlan(force = true) }.isSuccess
            _uiState.update {
                it.copy(
                    // 回到起始界面：会话已结束，PIN 不该继续挂在屏幕上
                    mode = SyncMode.IDLE,
                    pin = "",
                    progress = 1f,
                    summary = summary,
                    status = "",
                    message = if (replanned) "同步完成，今日计划已更新" else "同步完成",
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            _uiState.update {
                it.copy(
                    running = false,
                    progress = null,
                    error = error.message ?: "同步失败，请重试",
                    status = "",
                )
            }
        }
    }

    private fun publish(progress: SyncProgress) {
        _uiState.update {
            when (progress) {
                SyncProgress.WaitingForPeer -> it.copy(status = "等待对方连接…", progress = null)
                is SyncProgress.Connected -> it.copy(status = "已连接：${progress.peerName}", progress = 0f)
                is SyncProgress.Transferring -> it.copy(
                    status = "正在传输 ${(progress.percent * 100).toInt()}%",
                    progress = progress.percent,
                )
                SyncProgress.Applying -> it.copy(status = "正在写入本地数据…", progress = 0.95f)
            }
        }
    }

    private fun generatePin(): String = buildString {
        repeat(PIN_LENGTH) { append((0..9).random()) }
    }

    private companion object {
        const val PIN_LENGTH = 6

        const val PORT = SyncDefaults.TCP_PORT
    }
}
