package lab.x200s.raw;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A single process-wide worker prevents overlapping native working sets, including on service restart. */
public final class FusionService extends Service {
    private static final String CHANNEL = "rawframe.fusion";
    private static final int NOTICE = 713;
    private static final Map<String, Work> jobs = new LinkedHashMap<>();
    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "RawFrame fusion"));
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArraySet<Listener> listeners = new CopyOnWriteArraySet<>();
    private NotificationManager notifications;
    private boolean stopped;
    private int latestStart;
    private long lastNotice;

    /** Registered only while a screen is visible. Empty result means progress, not completion. */
    interface Listener {
        void onFusion(String id, String result);
    }

    static void listen(Listener listener) { listeners.add(listener); }
    static void detach(Listener listener) { listeners.remove(listener); }

    private static void announce(String id, String result) {
        for (Listener listener : listeners) listener.onFusion(id, result);
    }

    static final class Paused extends IOException {
        Paused(String reason) { super(reason); }
    }

    static final class Work {
        final String id;
        final long captureEndedMs;
        final long submittedMs = SystemClock.elapsedRealtime();
        volatile String status = "等待融合";
        volatile String interruption;
        private long checked;
        private FusionService owner;

        Work(String id, long captureEndedMs) {
            this.id = id;
            this.captureEndedMs = captureEndedMs;
        }

        boolean cancelled() { return interruption != null; }

        synchronized void check(Context app, File dir) throws IOException {
            if (interruption != null) throw new Paused(interruption);
            long now = SystemClock.elapsedRealtime();
            if (checked != 0 && now - checked < 400) return;
            PowerManager power = app.getSystemService(PowerManager.class);
            if (power.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_SEVERE)
                interruption = "设备温度过高，降温后重试";
            ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
            app.getSystemService(ActivityManager.class).getMemoryInfo(memory);
            if (memory.lowMemory || memory.availMem <= memory.threshold) interruption = "系统内存不足，请稍后重试";
            if (dir.getUsableSpace() < (128L << 20)) interruption = "空间不足，清理后重试";
            if (interruption != null) throw new Paused(interruption);
            checked = now;
        }
    }

    /** Reserve the cleanup lease before handing the group off from the capture writer. */
    static String submit(Context context, String id) {
        return submit(context, id, 0);
    }

    static synchronized String submit(Context context, String id, long captureEndedMs) {
        if (jobs.containsKey(id)) return "该组正在排队或融合";
        Work work = new Work(id, captureEndedMs);
        if (!RawHistory.beginWrite()) return "清理正在进行，请稍后从历史重试";
        jobs.put(id, work);
        try {
            Intent intent = new Intent(context, FusionService.class).putExtra("group", id);
            if (context.startForegroundService(intent) != null) return "已加入后台融合 · 可继续拍摄";
        } catch (RuntimeException | OutOfMemoryError restricted) {
            // Android may disallow a start if the last frame arrived after the UI left the foreground.
        }
        release(work);
        main.post(() -> announce(id, "未能启动后台服务，请从历史重试"));
        return "未能启动后台服务 · 请从历史重试";
    }

    private static synchronized void release(Work work) {
        if (jobs.remove(work.id, work)) RawHistory.endWrite();
    }

    static synchronized boolean active(String id) { return jobs.containsKey(id); }

    static synchronized String status(String id) {
        Work work = jobs.get(id);
        return work == null ? "" : work.status;
    }

    static synchronized String summary() {
        if (jobs.isEmpty()) return "";
        Work first = jobs.values().iterator().next();
        int waiting = jobs.size() - 1;
        return first.status + (waiting > 0 ? " · 另有 " + waiting + " 组排队" : "");
    }

    @Override public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
    }

    private Notification notice(String text) {
        Intent history = new Intent(this, HistoryActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, history,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("原帧 RAW · 后台融合").setContentText(text)
                .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true)
                .setCategory(Notification.CATEGORY_PROGRESS).build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        latestStart = startId;
        String id = intent == null ? null : intent.getStringExtra("group");
        Work work;
        synchronized (FusionService.class) {
            work = jobs.get(id);
            if (work == null || work.owner != null) {
                stopIfIdle();
                return START_NOT_STICKY;
            }
            work.owner = this;
        }
        try {
            if (stopped) throw new IllegalStateException("后台服务已停止");
            notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "后台照片融合",
                    NotificationManager.IMPORTANCE_LOW));
            int type = Build.VERSION.SDK_INT >= 35 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                    : ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            startForeground(NOTICE, notice(summary()), type);
            worker.execute(() -> process(work));
        } catch (RuntimeException | OutOfMemoryError rejected) {
            release(work);
            announce(id, "后台服务未启动，请从历史重试");
            stopIfIdle();
            return START_NOT_STICKY;
        }
        announce(id, "");
        return START_NOT_STICKY;
    }

    // A later start may arrive before an earlier completion reaches the main thread.
    private void stopIfIdle() {
        synchronized (FusionService.class) {
            for (Work work : jobs.values()) if (work.owner == this) return;
            stopSelfResult(latestStart);
        }
    }

    private void report(Work work, String text) {
        work.status = text;
        main.post(() -> {
            long now = SystemClock.elapsedRealtime();
            if (stopped || !active(work.id) || now - lastNotice < 700) return;
            lastNotice = now;
            announce(work.id, "");
            try {
                if (notifications.areNotificationsEnabled()) notifications.notify(NOTICE, notice(summary()));
            } catch (RuntimeException ignored) {
                // A revoked notification permission must not interrupt file processing.
            }
        });
    }

    private void process(Work work) {
        String result;
        PowerManager.WakeLock lock = null;
        try {
            PowerManager power = getSystemService(PowerManager.class);
            lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RawFrame:Fusion");
            lock.setReferenceCounted(false);
            lock.acquire(30 * 60 * 1000L);
            report(work, "检查融合输入");
            FusionJob job = new FusionJob(getApplicationContext(), work, text -> report(work, text));
            result = job.run();
        } catch (Exception | OutOfMemoryError | LinkageError failure) {
            result = "原片已保留 · " + PortableCamera.why(failure);
        } finally {
            release(work);
            if (lock != null && lock.isHeld()) lock.release();
        }
        String message = result;
        main.post(() -> {
            announce(work.id, message);
            if (stopped) return;
            try {
                if (!notifications.areNotificationsEnabled()) return;
                Notification done = new Notification.Builder(this, CHANNEL)
                        .setSmallIcon(android.R.drawable.ic_menu_camera).setContentTitle("原帧 RAW")
                        .setContentText(message).setContentIntent(notice(message).contentIntent)
                        .setAutoCancel(true).setOnlyAlertOnce(true).build();
                notifications.notify(NOTICE + 1, done);
            } catch (RuntimeException ignored) {
                // The manifest and history remain authoritative when notices are unavailable.
            } finally {
                stopIfIdle();
            }
        });
    }

    private void interruptJobs(String reason) {
        synchronized (FusionService.class) {
            for (Work work : jobs.values()) {
                if (work.owner == this && !work.cancelled()) work.interruption = reason;
            }
        }
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_MODERATE)
            interruptJobs("系统内存紧张，可从历史重试");
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        interruptJobs("系统内存不足，可从历史重试");
    }

    @Override public void onTimeout(int startId, int fgsType) {
        stopped = true;
        interruptJobs("后台处理已达到系统时间限制");
        stopSelf();
    }

    @Override public void onDestroy() {
        stopped = true;
        interruptJobs("后台服务已停止");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
