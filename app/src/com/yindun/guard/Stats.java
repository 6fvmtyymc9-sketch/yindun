package com.yindun.guard;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Stats —— 首页上的几个数字：今天检查了多少、守护了几天、最近一次提醒
 * ============================================================
 * 首页要像一个"一直在工作"的产品，就得拿出真实的数字，而不是写死一句"我在看着"。
 * 日计数包括：短信几条、来电几通、提醒几次，按天清零。
 *
 * 最近十次保留等级、原因和时间，最后一条仍单独存一份，首页每次打开都能读到（原来只靠实时推送，
 * App 被杀掉重开后"最近一次提醒"就丢了）。
 * ============================================================
 */
public class Stats {

    private static final String SP = "yindun_stats";
    private static Context app;

    /** 守护服务启动时调一次，让没有 Context 的地方（EventBus）也能记数 */
    public static void init(Context c) {
        app = c.getApplicationContext();
    }

    static Context ctx() { return app; }

    public static void alert(String level, String why) {
        if (app != null) alert(app, level, why);
    }

    // 下一条预警的来源（短信号码 / 微信联系人 / 来电号码 + 一句原文）。
    // 由各入口在 pushAlert 前顺手登记，10 秒内被 alert() 取走，过期作废，避免张冠李戴。
    private static String srcCh = "", srcFrom = "", srcText = "";
    private static long srcAt = 0;

    public static synchronized void source(String channel, String from, String text) {
        srcCh = channel == null ? "" : channel;
        srcFrom = from == null ? "" : from.trim();
        String t = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        srcText = t.length() > 60 ? t.substring(0, 60) : t;
        srcAt = System.currentTimeMillis();
    }

    public static void sms(Context c)   { bump(c, "sms"); }
    public static void call(Context c)  { bump(c, "call"); }
    public static void wechat(Context c) { bump(c, "wx"); }

    /** 记一次提醒（watch 级只是记一笔，不算"提醒"） */
    public static synchronized void alert(Context c, String level, String why) {
        if (!"warn".equals(level) && !"high".equals(level) && !"block".equals(level)) return;
        bump(c, "alert");
        SharedPreferences prefs = sp(c);
        long now = System.currentTimeMillis();
        String reason = why == null ? "" : why;
        SharedPreferences.Editor edit = prefs.edit()
                .putString("last_level", level)
                .putString("last_why", reason)
                .putLong("last_at", now);
        try {
            JSONArray old = recent(prefs);
            JSONObject row = entry(level, reason, now);
            if (now - srcAt < 10000L) {
                row.put("ch", srcCh).put("from", srcFrom).put("text", srcText);
                srcAt = 0;
            }
            JSONArray next = new JSONArray().put(row);
            for (int i = 0; i < old.length() && next.length() < 10; i++) {
                if (old.optJSONObject(i) != null) next.put(old.optJSONObject(i));
            }
            edit.putString("recent", next.toString());
        } catch (JSONException ignored) {
            edit.remove("recent");
        }
        edit.apply();
    }

    private static JSONObject entry(String level, String why, long ts) throws JSONException {
        return new JSONObject().put("level", level).put("why", why).put("ts", ts);
    }

    // 升级前仅存 last_*。首次读取或数组损坏时保留这条真实记录。
    private static JSONArray recent(SharedPreferences prefs) throws JSONException {
        String saved = prefs.getString("recent", null);
        if (saved != null) {
            try {
                return new JSONArray(saved);
            } catch (JSONException ignored) {
                // 仍可以从旧字段恢复最近一次预警。
            }
        }
        JSONArray rows = new JSONArray();
        long ts = prefs.getLong("last_at", 0);
        if (ts > 0) rows.put(entry(prefs.getString("last_level", ""), prefs.getString("last_why", ""), ts));
        return rows;
    }

    /** 给首页的 JSON */
    public static String json(Context c) {
        try {
            rollDay(c);
            SharedPreferences s = sp(c);
            JSONObject o = new JSONObject();
            o.put("days", days(c));
            o.put("recent", recent(s));
            o.put("sms", s.getInt("sms", 0));
            o.put("call", s.getInt("call", 0));
            o.put("wx", s.getInt("wx", 0));
            o.put("alert", s.getInt("alert", 0));
            long at = s.getLong("last_at", 0);
            if (at > 0) {
                JSONObject last = new JSONObject();
                last.put("level", s.getString("last_level", ""));
                last.put("why", s.getString("last_why", ""));
                last.put("time", new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(at)));
                last.put("mins", (System.currentTimeMillis() - at) / 60000L);
                last.put("today", today().equals(new SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(new Date(at))));
                o.put("last", last);
            }
            return o.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    // ---------------------------------------------------------

    private static synchronized void bump(Context c, String key) {
        rollDay(c);
        SharedPreferences s = sp(c);
        s.edit().putInt(key, s.getInt(key, 0) + 1).apply();
    }

    /** 过了零点，今天的计数清零 */
    private static synchronized void rollDay(Context c) {
        SharedPreferences s = sp(c);
        String d = today();
        if (!d.equals(s.getString("day", ""))) {
            s.edit().putString("day", d).putInt("sms", 0).putInt("call", 0)
                    .putInt("wx", 0).putInt("alert", 0).apply();
        }
    }

    /** 从安装那天算起守护了几天（含当天） */
    private static long days(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            long d = (System.currentTimeMillis() - pi.firstInstallTime) / 86400000L;
            return Math.max(1, d + 1);
        } catch (Exception e) {
            return 1;
        }
    }

    private static String today() {
        return new SimpleDateFormat("yyyyMMdd", Locale.CHINA).format(new Date());
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(SP, Context.MODE_PRIVATE);
    }
}
