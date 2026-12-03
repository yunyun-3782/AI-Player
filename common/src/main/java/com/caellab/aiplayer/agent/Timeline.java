package com.caellab.aiplayer.agent;

import com.caellab.aiplayer.world.WorldState;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * 世界线：把发生的事情按时间记一串，谁先谁后一眼能看到。
 * 聊天、受伤、死亡、重生、任务、记忆写入都往里记；模型用 get_timeline 查。
 * 只存在内存里，进程重启就没了——要长期留的事让 AI 自己写进 memory。
 */
public final class Timeline {
    private static final int MAX_EVENTS = 240;
    private static final Timeline INSTANCE = new Timeline();
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final Deque<Event> events = new ArrayDeque<>();

    private Timeline() {
    }

    public static Timeline get() {
        return INSTANCE;
    }

    public synchronized void record(String category, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        events.addLast(new Event(System.currentTimeMillis(), category == null ? "" : category, text.trim()));
        while (events.size() > MAX_EVENTS) {
            events.removeFirst();
        }
    }

    /** 换世界 / 重启服务器时清空，免得把上一局的时间线带进来。 */
    public synchronized void clear() {
        events.clear();
    }

    /** 存进存档状态用的一份拷贝。 */
    public synchronized List<WorldState.Event> snapshot(int count) {
        List<Event> list = recent(count);
        List<WorldState.Event> result = new ArrayList<>(list.size());
        for (Event event : list) {
            result.add(new WorldState.Event(event.millis, event.category, event.text));
        }
        return result;
    }

    /** 从存档恢复时间线；旧于两天的丢掉，免得重启后还挂着上一局的事。 */
    public synchronized void restore(List<WorldState.Event> saved) {
        events.clear();
        if (saved == null) {
            return;
        }
        long cutoff = System.currentTimeMillis() - 2L * 24 * 3600 * 1000;
        for (WorldState.Event event : saved) {
            if (event == null || event.millis < cutoff || event.text == null || event.text.isBlank()) {
                continue;
            }
            events.addLast(new Event(event.millis, event.category == null ? "" : event.category, event.text));
        }
        while (events.size() > MAX_EVENTS) {
            events.removeFirst();
        }
    }

    /** 最近 n 条，按时间正序。 */
    public synchronized List<Event> recent(int count) {
        List<Event> all = new ArrayList<>(events);
        int from = Math.max(0, all.size() - Math.max(1, count));
        return all.subList(from, all.size());
    }

    public synchronized List<Event> sinceSeconds(int seconds) {
        long from = System.currentTimeMillis() - Math.max(1, seconds) * 1000L;
        List<Event> result = new ArrayList<>();
        for (Event event : events) {
            if (event.millis >= from) {
                result.add(event);
            }
        }
        return result;
    }

    public synchronized String report(int count) {
        List<Event> list = recent(count);
        if (list.isEmpty()) {
            return "还没有事件记录";
        }
        StringBuilder sb = new StringBuilder("最近 ").append(list.size()).append(" 条事件（时间正序）：");
        for (Event event : list) {
            sb.append("\n- ").append(format(event));
        }
        return sb.toString();
    }

    public synchronized String reportCategory(String category, int count) {
        List<Event> filtered = new ArrayList<>();
        for (Event event : events) {
            if (category == null || category.isBlank() || event.category.equals(category)) {
                filtered.add(event);
            }
        }
        int from = Math.max(0, filtered.size() - Math.max(1, count));
        List<Event> list = filtered.subList(from, filtered.size());
        if (list.isEmpty()) {
            return "没有和「" + category + "」有关的事件";
        }
        StringBuilder sb = new StringBuilder("最近 ").append(list.size()).append(" 条「")
                .append(category).append("」事件：");
        for (Event event : list) {
            sb.append("\n- ").append(format(event));
        }
        return sb.toString();
    }

    /** 给 system prompt 用的紧凑版：只留最近几条，每条一行。 */
    public synchronized String brief(int count) {
        List<Event> list = recent(count);
        if (list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Event event : list) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append("- ").append(format(event));
        }
        return sb.toString();
    }

    public static String clock(long millis) {
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(millis), java.time.ZoneId.systemDefault())
                .format(CLOCK);
    }

    private static String format(Event event) {
        String time = clock(event.millis);
        return event.category.isBlank() ? time + " " + event.text : time + " [" + event.category + "] " + event.text;
    }

    public static final class Event {
        public final long millis;
        public final String category;
        public final String text;

        Event(long millis, String category, String text) {
            this.millis = millis;
            this.category = category;
            this.text = text;
        }

        @Override
        public String toString() {
            return format(this);
        }
    }
}
