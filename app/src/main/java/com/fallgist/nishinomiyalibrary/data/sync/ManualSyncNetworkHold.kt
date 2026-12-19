package com.fallgist.nishinomiyalibrary.data.sync

import android.os.Build
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 手動同期のあいだ、アプリが裏に回っても OS に通信を止められないようにするための境界。
 * ui層の純Kotlin Controllerが WorkManager を知らずに済むよう、インターフェースにしている。
 */
interface ManualSyncHold {
    suspend fun <T> during(block: suspend () -> T): T
}

/** 優先実行(expedited)ワーカーの登録部分。単体テストで差し替えるための小さな境界。 */
interface ManualSyncHoldRegistrar {
    /** この端末で登録してよいか。 */
    fun isSupported(): Boolean

    /** ワーカーを登録する。完了(Operation)は待たない。 */
    fun register()
}

/**
 * 手動同期のあいだだけ「実行中」を真にし、[ManualSyncHoldWorker]を併走させる。
 * 登録に失敗しても block は実行する(従来と同じ動作に戻るだけ)。
 * [during] は同時に1つだけ呼ぶこと(SyncUiController の Mutex が守っている)。重なると先に終わった側が偽に戻す。
 */
@Singleton
class ManualSyncNetworkHold @Inject constructor(
    private val registrar: ManualSyncHoldRegistrar,
) : ManualSyncHold {
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    override suspend fun <T> during(block: suspend () -> T): T {
        _running.value = true
        try {
            register()
            return block()
        } finally {
            // 正常・例外・キャンセルのいずれでも偽に戻す。
            _running.value = false
        }
    }

    private fun register() {
        try {
            if (registrar.isSupported()) registrar.register()
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            // 登録の失敗で同期を止めない。
        }
    }
}

@Singleton
class WorkManagerManualSyncHoldRegistrar @Inject constructor(
    private val workManager: WorkManager,
) : ManualSyncHoldRegistrar {
    override fun isSupported(): Boolean = isManualSyncHoldSupported(Build.VERSION.SDK_INT)

    override fun register() {
        workManager.enqueueUniqueWork(
            MANUAL_SYNC_HOLD_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            createManualSyncHoldWorkRequest(),
        )
    }
}

const val MANUAL_SYNC_HOLD_WORK_NAME = "manual_sync_hold"

/**
 * API 31(Android 12)未満では登録しない。expedited は API 31 未満だと
 * getForegroundInfo による常駐通知を要し、この通信遮断(Android 15 以降)も無いため。
 */
fun isManualSyncHoldSupported(sdkInt: Int): Boolean = sdkInt >= Build.VERSION_CODES.S

fun createManualSyncHoldWorkRequest(): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<ManualSyncHoldWorker>()
        .setConstraints(
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build(),
        )
        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        .build()
