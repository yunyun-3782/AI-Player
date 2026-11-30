package com.caellab.aiplayer.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 最近挨的打。血量一掉就记一条：谁打的、打掉多少、站在哪、打完还剩多少血。
 * 游戏线程写、模型线程读，统一加锁。
 */
public final class DamageLog {
    private static final int MAX_ENTRIES = 16;

    private final ArrayDeque<Entry> entries = new ArrayDeque<>();

    /** attacker 已经格式化成「名字(类型) @ (x, y, z)，距 N 格」，没有攻击者就是空串。 */
    public record Entry(long tick, long millis, float amount, String cause, String attacker, float healthAfter) {
        public float healthBefore() {
            return healthAfter + amount;
        }
    }

    public synchronized void record(long tick, float amount, String cause, String attacker, float healthAfter) {
        if (amount <= 0.01f) {
            return;
        }
        entries.addLast(new Entry(tick, System.currentTimeMillis(), amount,
                cause == null ? "" : cause, attacker == null ? "" : attacker, healthAfter));
        while (entries.size() > MAX_ENTRIES) {
            entries.removeFirst();
        }
    }

    public synchronized List<Entry> since(long tick) {
        List<Entry> result = new ArrayList<>();
        for (Entry entry : entries) {
            if (entry.tick() > tick) {
                result.add(entry);
            }
        }
        return result;
    }

    public synchronized List<Entry> recent(int seconds) {
        long from = System.currentTimeMillis() - Math.max(1, seconds) * 1000L;
        List<Entry> result = new ArrayList<>();
        for (Entry entry : entries) {
            if (entry.millis() >= from) {
                result.add(entry);
            }
        }
        return result;
    }

    public synchronized Entry latest() {
        return entries.peekLast();
    }

    /** 给 get_recent_damage 用：带时间和完整攻击者信息。 */
    public synchronized String report(int seconds) {
        List<Entry> list = recent(seconds);
        if (list.isEmpty()) {
            return "最近 " + Math.max(1, seconds) + " 秒没有受伤";
        }
        float total = 0;
        for (Entry entry : list) {
            total += entry.amount();
        }
        StringBuilder sb = new StringBuilder("最近 " + Math.max(1, seconds) + " 秒受到 ")
                .append(num(total)).append(" 点伤害（").append(list.size()).append(" 次）：");
        for (Entry entry : list) {
            sb.append("\n- ").append(describe(entry));
        }
        return sb.toString();
    }

    /**
     * 血量比上次汇报少了时附上的短报告。压缩成一行，够模型判断「谁在打我、要不要跑」。
     */
    public synchronized String summarySince(long tick, float healthBefore, float healthAfter) {
        float lost = Math.max(0, healthBefore - healthAfter);
        StringBuilder sb = new StringBuilder("伤害记录：血量 ").append(num(healthBefore)).append("→")
                .append(num(healthAfter)).append("（-").append(num(lost)).append("）");
        List<Entry> list = since(tick);
        if (list.isEmpty()) {
            sb.append("，没捕捉到具体来源（可能是命令、药水、摔落或环境）");
            return sb.toString();
        }
        float total = 0;
        for (Entry entry : list) {
            total += entry.amount();
        }
        sb.append("，记录到 ").append(num(total)).append(" 点：");
        int shown = 0;
        for (int i = list.size() - 1; i >= 0 && shown < 3; i--, shown++) {
            if (shown > 0) {
                sb.append("；");
            }
            sb.append(describe(list.get(i)));
        }
        return sb.toString();
    }

    public static String describe(Entry entry) {
        StringBuilder sb = new StringBuilder();
        sb.append(ago(entry.millis())).append(' ')
                .append(entry.cause().isBlank() ? "受伤" : entry.cause()).append(' ')
                .append(num(entry.amount())).append("（").append(num(entry.healthBefore())).append("→")
                .append(num(entry.healthAfter())).append("）");
        if (!entry.attacker().isBlank()) {
            sb.append("：").append(entry.attacker());
        }
        return sb.toString();
    }

    public static String ago(long millis) {
        long seconds = Math.max(0, (System.currentTimeMillis() - millis) / 1000L);
        if (seconds < 2) {
            return "刚刚";
        }
        if (seconds < 60) {
            return seconds + " 秒前";
        }
        return (seconds / 60) + " 分钟前";
    }

    private static String num(float value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }
}
