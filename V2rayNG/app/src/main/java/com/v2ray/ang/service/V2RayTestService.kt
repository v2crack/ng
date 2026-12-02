package com.v2ray.ang.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.TestServiceEvent
import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.extension.serializable
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.MessageUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class V2RayTestService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeWorker: RealPingWorkerService? = null
    private var generation = 0L
    private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        destroyed = true
        ++generation
        activeWorker?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val message = intent?.serializable<TestServiceMessage>("content")
        if (message == null) {
            if (activeWorker == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (message.key != AppConfig.MSG_MEASURE_CONFIG && message.key != AppConfig.MSG_MEASURE_CONFIG_CANCEL) {
            if (activeWorker == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val requestGeneration = ++generation
        val previous = activeWorker
        previous?.cancel()
        scope.launch {
            // Native measurement is blocking and cannot be interrupted by coroutine cancellation.
            // Drain the old worker before starting another pool, keeping the GLOBAL bound intact.
            previous?.join()
            if (destroyed) return@launch
            if (requestGeneration != generation) {
                if (message.key == AppConfig.MSG_MEASURE_CONFIG) {
                    MessageUtil.sendMsg2UI(this@V2RayTestService, AppConfig.MSG_MEASURE_CONFIG_FINISH,
                        TestServiceEvent(message.requestId, status = "-1"))
                }
                return@launch
            }
            activeWorker = null
            if (message.key == AppConfig.MSG_MEASURE_CONFIG_CANCEL) {
                stopSelfResult(startId)
                return@launch
            }
            val guids = (if (message.serverGuids.isNotEmpty()) {
                message.serverGuids
            } else if (message.subscriptionId.isNotEmpty()) {
                MmkvManager.decodeServerList(message.subscriptionId)
            } else {
                MmkvManager.decodeAllServerList()
            }).distinct()
            // Empty requests still have exactly one terminal event.
            if (guids.isEmpty()) {
                MessageUtil.sendMsg2UI(this@V2RayTestService, AppConfig.MSG_MEASURE_CONFIG_FINISH,
                    TestServiceEvent(message.requestId, status = "0"))
                stopSelfResult(startId)
                return@launch
            }
            val worker = RealPingWorkerService(this@V2RayTestService, guids, message.requestId) { status ->
                scope.launch {
                    MessageUtil.sendMsg2UI(this@V2RayTestService, AppConfig.MSG_MEASURE_CONFIG_FINISH,
                        TestServiceEvent(message.requestId, status = status))
                    if (requestGeneration == generation) {
                        activeWorker = null
                        stopSelfResult(startId)
                    }
                }
            }
            activeWorker = worker
            worker.start()
        }
        return START_NOT_STICKY
    }
}
