package com.melonhu.indexrecord.nas

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.util.Log
import kotlinx.coroutines.*

/**
 * One persisted request per lane. Installing additional work must not replace a
 * running job or reset its backoff. A periodic check covers process death before
 * publication of an event and never grants permission to bypass the user's rules.
 */
internal object NasSyncJobs {
    const val RECORDS = 0x495201
    const val MEDIA = 0x495202
    const val PERIODIC = 0x495203
    private const val SAFETY_INTERVAL = 6 * 60 * 60 * 1000L
    private const val INITIAL_DELAY = 20_000L

    data class Constraints(val wifi: Boolean, val charging: Boolean)

    fun constraints(cfg: NasConfigSnapshot, job: Int): Constraints? {
        if (!cfg.isConfigured) return null
        return when (job) {
            RECORDS -> if (cfg.autoSyncEnabled) Constraints(cfg.syncWifiOnly, cfg.syncChargingOnly) else null
            MEDIA -> if (cfg.mediaRelayEnabled) Constraints(cfg.mediaRelayWifiOnly, false) else null
            PERIODIC -> if (cfg.autoSyncEnabled || cfg.mediaRelayEnabled) Constraints(
                (!cfg.autoSyncEnabled || cfg.syncWifiOnly) && (!cfg.mediaRelayEnabled || cfg.mediaRelayWifiOnly),
                cfg.autoSyncEnabled && cfg.syncChargingOnly && !cfg.mediaRelayEnabled
            ) else null
            else -> null
        }
    }

    @Synchronized
    fun request(context: Context, id: Int) {
        try {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val current = scheduler.getPendingJob(id)
            val conditions = constraints(NasSettings.current(), id)
            if (conditions == null) {
                if (current != null) scheduler.cancel(id)
                return
            }
            val wifi = conditions.wifi
            val charging = conditions.charging
            if (current != null && current.extras.getBoolean("wifi") == wifi &&
                current.extras.getBoolean("power") == charging) return
            val job = JobInfo.Builder(id, ComponentName(context, NasSyncJobService::class.java))
                .setPersisted(true)
                .setRequiresCharging(charging)
                .setRequiresBatteryNotLow(true)
                .setExtras(android.os.PersistableBundle().apply {
                    putBoolean("wifi", wifi)
                    putBoolean("power", charging)
                })
                .setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            if (wifi && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                job.setRequiredNetwork(NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build())
            } else {
                // Android 8 has no Wi-Fi-only constraint. Recheck the active transport before every push.
                job.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            }
            if (id == PERIODIC) job.setPeriodic(SAFETY_INTERVAL) else job.setMinimumLatency(INITIAL_DELAY)
            if (scheduler.schedule(job.build()) != JobScheduler.RESULT_SUCCESS) {
                Log.w("NasJobs", "System declined NAS recovery job $id")
            }
        } catch (e: Exception) {
            Log.w("NasJobs", "JobScheduler unavailable: ${e.javaClass.simpleName}")
        }
    }
}

class NasSyncJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val jobId = params.jobId
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val retry = try {
                withContext(Dispatchers.IO) {
                    val periodic = jobId == NasSyncJobs.PERIODIC
                    val data = if (periodic || jobId == NasSyncJobs.RECORDS) NasSyncManager.runBackgroundSync() else false
                    val media = if (periodic || jobId == NasSyncJobs.MEDIA) NasMediaRelayManager.runBackgroundRelay() else false
                    data || media
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("NasJobs", "Background recovery failed: ${error.javaClass.simpleName}")
                true
            }
            if (running[jobId] === coroutineContext[Job]) {
                running.remove(jobId)
                jobFinished(params, retry && jobId != NasSyncJobs.PERIODIC)
            }
        }
        running.put(jobId, job)?.cancel()
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return params.jobId != NasSyncJobs.PERIODIC &&
            NasSyncJobs.constraints(NasSettings.current(), params.jobId) != null
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
