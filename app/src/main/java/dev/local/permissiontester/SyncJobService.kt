package dev.local.permissiontester

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SyncJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val saved = PairingStore.load(this)
        if (saved == null || (!saved.pairing.permanent && System.currentTimeMillis() >= saved.pairing.expiry)) {
            PairingStore.clear(this)
            cancel(this)
            return false
        }

        // Try starting the foreground service (succeeds when battery-exempt or on Android < 12).
        SyncService.start(this)
        if (SyncService.isRunning) {
            return false
        }

        // Fallback when OS blocks background foreground-service start: run a direct sync pass.
        activeJob?.cancel()
        activeJob = scope.launch {
            var needsReschedule = false
            try {
                val outcome = performSyncPass(
                    context = this@SyncJobService,
                    saved = saved,
                    states = mutableMapOf(),
                    forceSync = true
                )
                if (outcome.rejected) {
                    PairingStore.clear(this@SyncJobService)
                    cancel(this@SyncJobService)
                } else if (outcome.snapCode != 204) {
                    needsReschedule = true
                }
            } catch (_: Exception) {
                needsReschedule = true
            } finally {
                jobFinished(params, needsReschedule)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        activeJob?.cancel()
        return PairingStore.load(this) != null
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 2001

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val existing = scheduler.allPendingJobs.any { it.id == JOB_ID }
            if (existing) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, SyncJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(15 * 60 * 1000L)
                .setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            runCatching { scheduler.schedule(info) }
        }

        fun cancel(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            runCatching { scheduler.cancel(JOB_ID) }
        }
    }
}
