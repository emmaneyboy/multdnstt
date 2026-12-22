package com.emmaneyboy.multdnstt.engine

import android.content.Context
import com.emmaneyboy.multdnstt.data.AppRepository
import com.emmaneyboy.multdnstt.data.SpeedTestRepository
import com.emmaneyboy.multdnstt.speedtest.SpeedTestController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Minimal application-scoped graph. */
object AppGraph {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var repository: AppRepository? = null
    private var speedTestRepository: SpeedTestRepository? = null
    private var speedTestController: SpeedTestController? = null

    fun repository(context: Context): AppRepository = synchronized(this) {
        repository ?: AppRepository(context.applicationContext).also { repository = it }
    }

    fun speedTestRepository(context: Context): SpeedTestRepository = synchronized(this) {
        speedTestRepository ?: SpeedTestRepository(context.applicationContext).also {
            speedTestRepository = it
        }
    }

    fun speedTestController(context: Context): SpeedTestController = synchronized(this) {
        speedTestController ?: SpeedTestController(
            context = context.applicationContext,
            scope = appScope,
            repository = speedTestRepository(context),
            appRepository = repository(context),
        ).also { speedTestController = it }
    }

    fun init(context: Context) {
        repository(context)
        speedTestController(context)
    }
}
