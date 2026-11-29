package com.hamsa.chat;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

/**
 * A quiet check every 15 minutes (kept across restarts): if "stay connected" is on but the phone has ended the
 * service anyway (some phones do, after the app is swiped away), it starts it again.
 */
public class KeepAliveJob extends JobService {
    private static final int ID = 4242;

    static void schedule(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            for (JobInfo j : js.getAllPendingJobs()) if (j.getId() == ID) return;
            js.schedule(new JobInfo.Builder(ID, new ComponentName(c, KeepAliveJob.class))
                    .setPeriodic(15 * 60 * 1000L).setPersisted(true).build());
        } catch (Exception ignored) { }
    }

    static void cancel(Context c) {
        try { JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE); if (js != null) js.cancel(ID); } catch (Exception ignored) { }
    }

    @Override
    public boolean onStartJob(JobParameters p) {
        if (Engine.alwaysOn(this) && !KeepAliveService.running) KeepAliveService.start(this);
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters p) { return false; }
}
