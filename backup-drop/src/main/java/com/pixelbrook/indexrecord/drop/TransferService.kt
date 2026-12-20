package com.pixelbrook.indexrecord.drop

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors

class TransferService : JobService() {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var active: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        active = params
        val app = applicationContext
        executor.execute {
            var retry = false
            try {
                val pair = app.pairing() ?: return@execute
                val client = DropClient(pair)
                for (item in app.queue(pair).items()) {
                    if (active !== params || app.pairing()?.scope != pair.scope) break
                    if (item.transmit(client)) retry = true
                }
            } catch (_: Exception) {
                retry = true
            } finally {
                main.post {
                    if (active === params) {
                        active = null
                        jobFinished(params, retry)
                    }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (active === params) active = null
        return true
    }

    companion object {
        private val executor = Executors.newSingleThreadExecutor()
        fun schedule(context: Context) {
            val net = if (context.prefs().getBoolean("unmetered",true))
                JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY
            val job = JobInfo.Builder(701,ComponentName(context,TransferService::class.java))
                .setRequiredNetworkType(net).setPersisted(true)
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL).build()
            check(context.getSystemService(JobScheduler::class.java).schedule(job) == JobScheduler.RESULT_SUCCESS)
        }
    }
}
