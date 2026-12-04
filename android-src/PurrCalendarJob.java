package com.purrminders.cats;

import android.Manifest;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.os.Build;
import android.provider.CalendarContract;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import com.capacitorjs.plugins.localnotifications.LocalNotification;
import com.capacitorjs.plugins.localnotifications.LocalNotificationManager;
import com.capacitorjs.plugins.localnotifications.NotificationStorage;
import com.capacitorjs.plugins.localnotifications.TimedNotificationPublisher;
import com.getcapacitor.CapConfig;
import com.getcapacitor.JSObject;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Keeps Purrminders' reminders for your phone-calendar events right while the app is closed.
 * Android runs this job whenever anything in the phone's calendar changes (Samsung Calendar,
 * Google Calendar, ...). It re-reads the next few days and moves, adds or removes Sesame's
 * "in 1 hour" reminders, exactly as the app itself would. If anything goes wrong it does
 * nothing, and the app fixes things the next time it is opened.
 */
public class PurrCalendarJob extends JobService {
    static final int JOB_ID = 7311;
    static final int MAX = 80;

    /** Ask Android to wake us when the calendar changes (call on app start, boot and after updates). */
    public static void schedule(Context ctx) {
        try {
            JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            JobInfo.Builder b = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, PurrCalendarJob.class));
            b.addTriggerContentUri(new JobInfo.TriggerContentUri(CalendarContract.CONTENT_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS));
            b.setTriggerContentUpdateDelay(3000);
            b.setTriggerContentMaxDelay(30000);
            js.schedule(b.build());
        } catch (Throwable e) { }
    }

    @Override
    public boolean onStartJob(final JobParameters params) {
        final Context ctx = getApplicationContext();
        new Thread(() -> {
            try { sync(ctx); } catch (Throwable e) { }
            schedule(ctx);
            jobFinished(params, false);
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) { return true; }

    /* the same id the app gives a reminder (nvHash in the app) */
    static int nvHash(String s) {
        int h = (int) 2166136261L;
        for (int i = 0; i < s.length(); i++) { h ^= s.charAt(i); h *= 16777619; }
        return ((h >>> 1) % 2000000000) + 1;
    }

    static String pad(int n) { return n < 10 ? "0" + n : String.valueOf(n); }

    static String dkey(Calendar c) { return c.get(Calendar.YEAR) + "-" + pad(c.get(Calendar.MONTH) + 1) + "-" + pad(c.get(Calendar.DAY_OF_MONTH)); }

    /* times written the way the app writes them (it sends samples of 1:05 PM and 1:05 AM) */
    static String fmtTime(Calendar c, JSONObject cfg) {
        int h = c.get(Calendar.HOUR_OF_DAY), m = c.get(Calendar.MINUTE);
        String t13 = cfg.optString("t13", ""), t01 = cfg.optString("t01", "");
        if (t13.startsWith("13")) return (t01.startsWith("01") ? pad(h) : String.valueOf(h)) + ":" + pad(m);
        String pm = t13.startsWith("1:05") ? t13.substring(4) : " PM", am = t01.startsWith("1:05") ? t01.substring(4) : " AM";
        int h12 = h % 12 == 0 ? 12 : h % 12;
        return h12 + ":" + pad(m) + (h < 12 ? am : pm);
    }

    static void sync(Context ctx) throws Exception {
        SharedPreferences sp = ctx.getSharedPreferences("CapacitorStorage", Context.MODE_PRIVATE);
        JSONObject cfg = new JSONObject(sp.getString("purr_cal_cfg", "{}"));
        if (!cfg.optBoolean("on", false) || !cfg.optBoolean("alerts", true)) return;
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return;
        if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return;

        long now = System.currentTimeMillis(), end = now + cfg.optInt("days", 7) * 86400000L;
        Set<String> hidden = new HashSet<>(), alerted = new HashSet<>();
        JSONArray ha = cfg.optJSONArray("hidden"); if (ha != null) for (int i = 0; i < ha.length(); i++) hidden.add(ha.optString(i));
        JSONArray aa = cfg.optJSONArray("alerted"); if (aa != null) for (int i = 0; i < aa.length(); i++) alerted.add(aa.optString(i));
        String morning = cfg.optString("morning", "09:00"), ch = cfg.optString("ch", "alerts");
        int mh = 9, mm = 0;
        try { String[] p = morning.split(":"); mh = Integer.parseInt(p[0]); mm = Integer.parseInt(p[1]); } catch (Exception e) { }

        // 1. what the reminders should be now
        String[] proj = { CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.CALENDAR_ID, CalendarContract.Instances.EVENT_LOCATION };
        Map<Integer, JSObject> want = new HashMap<>();
        Map<Integer, Long> wantAt = new HashMap<>();
        Map<Integer, String> wantKey = new HashMap<>();
        Cursor c = CalendarContract.Instances.query(ctx.getContentResolver(), proj, now - 2 * 86400000L, end + 2 * 86400000L);
        if (c == null) return;
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        try {
            while (c.moveToNext()) {
                String id = c.getString(0), title = c.getString(1), where = c.getString(5);
                long begin = c.getLong(2);
                boolean allDay = c.getInt(3) != 0;
                if (hidden.contains(String.valueOf(c.getLong(4)))) continue;
                Calendar start = Calendar.getInstance();
                if (allDay) {
                    Calendar u = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
                    u.setTimeInMillis(begin);
                    start.clear();
                    start.set(u.get(Calendar.YEAR), u.get(Calendar.MONTH), u.get(Calendar.DAY_OF_MONTH), 0, 0, 0);
                } else start.setTimeInMillis(begin);
                long startMs = start.getTimeInMillis(), at;
                if (allDay) {
                    Calendar a = (Calendar) start.clone();
                    a.set(Calendar.HOUR_OF_DAY, mh); a.set(Calendar.MINUTE, mm);
                    at = a.getTimeInMillis();
                } else at = startMs - 3600000L;
                if (at <= now || at > end) continue;
                String key = "cal|" + dkey(start) + "|" + id + "|" + startMs;
                if (alerted.contains(key)) continue;
                String t = title == null || title.isEmpty() ? "(no title)" : title;
                if (t.length() > 120) t = t.substring(0, 120);
                String w = where == null ? "" : (where.length() > 80 ? where.substring(0, 80) : where);
                String body = (allDay ? "Today, all day" : "In 1 hour · " + fmtTime(start, cfg)) + (w.isEmpty() ? "" : " · " + w) + " · from your calendar";
                int nid = nvHash(key);
                long fire = (at / 60000L) * 60000L + 1000L;
                JSObject n = new JSObject();
                n.put("id", nid);
                n.put("title", "🐾 Sesame: " + t);
                n.put("body", body);
                JSObject sch = new JSObject();
                sch.put("at", iso.format(new java.util.Date(fire)));
                sch.put("allowWhileIdle", true);
                n.put("schedule", sch);
                n.put("channelId", ch);
                if (!"alerts".equals(ch)) n.put("sound", ch + ".ogg");
                n.put("smallIcon", "ic_stat_purr");
                n.put("iconColor", "#ff9a62");
                JSObject extra = new JSObject();
                JSONArray keys = new JSONArray(); keys.put(key);
                extra.put("keys", keys);
                n.put("extra", extra);
                want.put(nid, n); wantAt.put(nid, fire); wantKey.put(nid, key);
            }
        } finally { c.close(); }
        // keep the soonest ones if there are a lot
        if (want.size() > MAX) {
            List<Integer> ids = new ArrayList<>(want.keySet());
            Collections.sort(ids, (x, y) -> Long.compare(wantAt.get(x), wantAt.get(y)));
            for (int i = MAX; i < ids.size(); i++) want.remove(ids.get(i));
        }

        // 2. what is set now: the calendar reminders already waiting
        NotificationStorage storage = new NotificationStorage(ctx);
        Map<Integer, LocalNotification> have = new HashMap<>();
        for (LocalNotification ln : storage.getSavedNotifications()) {
            try {
                JSObject ex = ln.getExtra();
                JSONArray ks = ex == null ? null : ex.optJSONArray("keys");
                if (ks == null || ks.length() == 0 || !ks.optString(0).startsWith("cal|")) continue;
                if (ln.getSchedule() == null || ln.getSchedule().getAt() == null || ln.getSchedule().getAt().getTime() <= now) continue;
                have.put(ln.getId(), ln);
            } catch (Exception e) { }
        }

        // 3. remove the ones that moved away or were deleted, set the new and changed ones
        for (Integer id : have.keySet()) {
            if (want.containsKey(id)) continue;
            cancelTimer(ctx, id);
            storage.deleteNotification(String.valueOf(id));
        }
        List<LocalNotification> fresh = new ArrayList<>();
        for (Map.Entry<Integer, JSObject> e : want.entrySet()) {
            LocalNotification old = have.get(e.getKey());
            JSObject n = e.getValue();
            if (old != null && old.getSchedule().getAt().getTime() == wantAt.get(e.getKey())
                && n.getString("title").equals(old.getTitle()) && n.getString("body").equals(old.getBody())) continue;
            fresh.add(LocalNotification.buildNotificationFromJSObject(n));
        }
        if (!fresh.isEmpty()) {
            LocalNotificationManager mgr = new LocalNotificationManager(storage, null, ctx, CapConfig.loadDefault(ctx));
            mgr.schedule(null, fresh);
            storage.appendNotifications(fresh);
        }

        // 4. tell the app what was set, so the ones that ring before it opens count as shown
        JSONArray list = new JSONArray();
        for (Integer id : want.keySet()) {
            JSONObject o = new JSONObject();
            o.put("id", id); o.put("at", wantAt.get(id));
            JSONArray k = new JSONArray(); k.put(wantKey.get(id)); o.put("keys", k);
            list.put(o);
        }
        sp.edit().putString("purr_cal_native", list.toString()).putString("purr_cal_synced", String.valueOf(now)).apply();
    }

    static void cancelTimer(Context ctx, int id) {
        try {
            Intent i = new Intent(ctx, TimedNotificationPublisher.class);
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
            PendingIntent pi = PendingIntent.getBroadcast(ctx, id, i, flags);
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (pi != null && am != null) am.cancel(pi);
        } catch (Exception e) { }
    }
}
