package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.bg.GuardedProcessPool
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.fmt.buildConfig
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import libcore.Libcore
import moe.matsuri.nb4a.net.LocalResolverImpl
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class TestInstance(
    profile: ProxyEntity,
    val link: String,
    private val timeout: Int,
    private val byeDpiOverridePresetId: String? = null,
) : BoxInstance(profile) {

    suspend fun doTest(): Int {
        return suspendCancellableCoroutine { c ->
            val resumed = AtomicBoolean(false)
            fun finishWithResult(value: Int) {
                if (resumed.compareAndSet(false, true) && c.isActive) {
                    c.resume(value)
                }
            }
            fun finishWithError(err: Throwable) {
                if (resumed.compareAndSet(false, true) && c.isActive) {
                    c.resumeWithException(err)
                }
            }
            c.invokeOnCancellation {
                runOnDefaultDispatcher {
                    runCatching { close() }
                }
            }
            processes = GuardedProcessPool {
                Logs.w(it)
                finishWithError(it)
            }
            runOnDefaultDispatcher {
                use {
                    try {
                        init()
                        launch()
                        if (processes.processCount > 0) {
                            // wait for plugin start
                            delay(500)
                        }
                        finishWithResult(Libcore.urlTest(box, link, timeout))
                    } catch (e: Exception) {
                        finishWithError(e)
                    }
                }
            }
        }
    }

    override fun buildConfig() {
        config = buildConfig(profile, true, byeDpiOverridePresetId = byeDpiOverridePresetId)
    }

    override suspend fun loadConfig() {
        // don't call destroyAllJsi here
        if (BuildConfig.DEBUG) Logs.d(config.config)
        box = Libcore.newSingBoxInstance(config.config, LocalResolverImpl)
    }

}
