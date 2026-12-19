package com.fallgist.nishinomiyalibrary.data.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * 手動同期のあいだ、プロセスを OS の通信遮断から守るためだけに居るワーカー。
 * 通信・同期・DB操作はしない。実行中が偽になる(同期が終わる)まで待つだけ。
 * プロセスが作り直された場合は実行中が偽なので、すぐ終わる。
 */
class ManualSyncHoldWorker(
    appContext: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(appContext, parameters) {
    override suspend fun doWork(): Result {
        val hold = EntryPointAccessors.fromApplication(
            applicationContext,
            ManualSyncHoldWorkerEntryPoint::class.java,
        ).manualSyncNetworkHold()
        awaitManualSyncFinished(hold.running)
        return Result.success()
    }
}

/** 実行中が偽になるまで待つ。初めから偽ならすぐ戻る。 */
suspend fun awaitManualSyncFinished(running: StateFlow<Boolean>) {
    running.first { !it }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ManualSyncHoldWorkerEntryPoint {
    fun manualSyncNetworkHold(): ManualSyncNetworkHold
}
