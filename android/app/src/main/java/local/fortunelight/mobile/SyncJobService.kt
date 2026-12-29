package local.fortunelight.mobile

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

object SyncScheduler {
    internal const val PERIODIC = 411
    private const val NOW = 412
    fun restore(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        scheduler.schedule(JobInfo.Builder(PERIODIC, ComponentName(context, SyncJobService::class.java))
            .setPersisted(true)
            .setPeriodic(15 * 60 * 1000L).setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build())
    }
    // Give a bank alert and the matching wallet callback time to arrive together.
    fun afterCapture(context: Context) {
        if (!AppSettings(context).remoteEnabled) return
        context.getSystemService(JobScheduler::class.java).schedule(
            JobInfo.Builder(413, ComponentName(context, SyncJobService::class.java))
                .setMinimumLatency(5000L).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build())
    }
    fun soon(context: Context) {
        context.getSystemService(JobScheduler::class.java).schedule(
            JobInfo.Builder(NOW, ComponentName(context, SyncJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build())
    }
}

class SyncJobService : JobService() {
    private val executor = Executors.newSingleThreadExecutor()
    private val cancellations = ConcurrentHashMap<Int, AtomicBoolean>()
    override fun onStartJob(params: JobParameters): Boolean {
        val stopped = AtomicBoolean(false)
        cancellations[params.jobId] = stopped
        executor.execute {
            var retry = false
            try {
              val settings = AppSettings(this)
              // A missed alarm must not leave clear items in OBSERVED indefinitely.
              if (params.jobId == SyncScheduler.PERIODIC && settings.reminderEnabled) {
                  val now = java.time.ZonedDateTime.now()
                  val cutoff = now.withHour(settings.reminderHour).withMinute(settings.reminderMinute)
                      .withSecond(0).withNano(0)
                  val last = if (cutoff.isAfter(now)) cutoff.minusDays(1) else cutoff
                  LedgerStore(this).use { it.settle(last.toInstant().toEpochMilli()) }
                  ReminderScheduler.catchUp(this)
              }
              CaptureHealth.reconnect(this)
              CaptureHealth.check(this)
              val pairing = settings.pairing()
              val network = getSystemService(ConnectivityManager::class.java)
              val capabilities = network.getNetworkCapabilities(network.activeNetwork)
              if (pairing == null) {
                  settings.syncStatus = "未配对；手机账目继续保留"
              } else if (pairing.remote && capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) != true) {
                  settings.syncStatus = "等待联网，账目仍在手机"
                  retry = true
              } else if (!pairing.remote && (capabilities == null || !(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)))) {
                  settings.syncStatus = "等待与 Windows 同一私网的 Wi-Fi；账目仍在手机"
                  retry = true
              } else PinnedClient(pairing).use { client ->
               LedgerStore(this).use { store ->
                if (pairing.remote) {
                    installIroh(applicationContext)
                    store.settle(System.currentTimeMillis() - 4000L, automaticOnly = true)
                }
                val attempted = mutableSetOf<String>()
                var pending = store.pendingSync()
                while (pending.isNotEmpty() && !retry && !stopped.get()) {
                  for (entry in pending) {
                    if (settings.pairing() != pairing) { retry = true; break }
                    attempted.add(entry.id)
                    if (stopped.get()) { retry = true; break }
                    if (!InFlightLedger.claim(entry.id)) continue
                    try {
                        val current = store.beginSync(entry.id) ?: continue
                        val reply = client.send(current)
                        settings.syncStatus = reply.message
                        if (reply.accepted) {
                            store.markSynced(entry.id, current)
                            settings.lastSync = System.currentTimeMillis()
                        } else if (reply.retry) {
                            retry = true
                            break
                        } else {
                            store.markRejected(entry.id, reply.errorCode ?: "invalid_entry")
                        }
                    } catch (_: SSLException) {
                        settings.syncStatus = "TLS 校验失败：证书指纹、有效期或主机不符；请核对手机时间并重新配对"
                        retry = true
                        break
                    } catch (_: Exception) {
                        settings.syncStatus = "Windows 暂不可达或连接中断；账目仍在手机，网络恢复后重试"
                        retry = true
                        break
                    } finally {
                        InFlightLedger.release(entry.id)
                    }
                  }
                  pending = store.pendingSync().filter { it.id !in attempted }
                }
                // A heartbeat and summaries are independent of whether new entries exist.
                if (!retry && !stopped.get() && settings.pairing() == pairing) {
                    try {
                        val response = client.health(CaptureHealth.payload(this, store.list()))
                        CaptureHealth.acceptSummaries(this, response, pairing)
                        if (!retry && !stopped.get()) {
                            if (pairing.history) {
                                val result = client.history(Mirror.revision(store.readableDatabase))
                                synchronized(FreedomBasis) {
                                    if (!stopped.get() && settings.pairing() == pairing)
                                        Mirror.accept(store.writableDatabase, result)
                                }
                            }
                            if (settings.pairing() == pairing) {
                                settings.lastSync = System.currentTimeMillis()
                                settings.syncStatus = if (pairing.history) "已连接电脑 · 历史已更新" else "已连接电脑 · 仅摘要"
                                CaptureHealth.syncRecovered(this)
                            }
                        }
                    } catch (_: Exception) {
                        if (!retry) settings.syncStatus = "电脑未应答或配对失效，沿用上次数据，稍后重试"
                        CaptureHealth.recordSyncFailure(this)
                        retry = true
                    }
                }
               }
              }
            } catch (_: LinkageError) {
                AppSettings(this).syncStatus = "跨网组件加载失败，请安装完整版。手机记录已保留"
                retry = true
            } catch (_: Exception) {
                retry = true
                runCatching { AppSettings(this).syncStatus = "手机本地同步暂未完成；记录未清除，稍后重试" }
            } finally {
                if (retry) runCatching { CaptureHealth.recordSyncFailure(this); CaptureHealth.check(this) }
                runCatching { sendBroadcast(android.content.Intent(ACTION_UPDATED).setPackage(packageName)) }
                if (CaptureTrace.active(this)) CaptureTrace.event(this, when {
                    stopped.get() -> "同步 · 系统中止任务"
                    retry -> "同步 · 尚未成功，等待重试"
                    AppSettings(this).pairing() == null -> "同步 · 未配对，仅保存在手机"
                    else -> "同步 · 已连接电脑"
                })
                cancellations.remove(params.jobId, stopped)
                if (!stopped.get()) jobFinished(params, retry)
            }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { cancellations.remove(params.jobId)?.set(true); return true }
    override fun onDestroy() { cancellations.values.forEach { it.set(true) }; executor.shutdown(); super.onDestroy() }
    companion object {
        const val ACTION_UPDATED = "local.fortunelight.mobile.UPDATED"
        private var installed = false
        @Synchronized private fun installIroh(context: Context) {
            if (!installed) {
                computer.iroh.IrohAndroid.installAndroidContext(context)
                installed = true
            }
        }
    }
}
