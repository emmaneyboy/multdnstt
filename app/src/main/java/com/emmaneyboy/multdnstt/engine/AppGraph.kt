package com.emmaneyboy.multdnstt.engine

import android.content.Context
import com.emmaneyboy.multdnstt.data.AppRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Minimal application-scoped graph. */
object AppGraph {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var repository: AppRepository? = null

    fun repository(context: Context): AppRepository = synchronized(this) {
        repository ?: AppRepository(context.applicationContext).also { repository = it }
    }

    fun init(context: Context) {
        repository(context)
    }
}
