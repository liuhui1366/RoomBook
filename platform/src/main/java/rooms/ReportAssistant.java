package rooms;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
final class ReportAssistant {
    record Query(String operation, String from, String to, String baseFrom, String baseTo,
                 String room, String order, Integer limit, String groupBy) {}
    record RoomRow(String from, String to, int roomId, String roomName, int bookedMinutes,
                   int availableMinutes, BigDecimal utilizationPercent) {}
    record PeakRow(int weekday, String start, int occupiedHalfHours) {}
    record Answer(String message, List<RoomRow> rooms, List<PeakRow> peaks,
                  BigDecimal changePoints, Integer focusRoom, List<Integer> noCapacity) {}
    record Reply(String conversationId, Query query, Answer answer) {}
    private record Context(String owner, Instant expires, Query query, Integer focusRoom) {}
    private record Period(LocalDate from, LocalDate to) {}

    private static final String PARAMETERS = """
        {"type":"object","additionalProperties":false,"properties":{
          "operation":{"type":"string","enum":["rank","compare","peak","unsupported"]},
          "from":{"type":"string"},"to":{"type":"string"},"baseFrom":{"type":"string"},"baseTo":{"type":"string"},
          "room":{"type":"string","description":"明确指定的房间名称或编号，指代上一轮房间用 previous"},
          "order":{"type":"string","enum":["asc","desc"]},
          "limit":{"type":"integer","minimum":1,"maximum":20},
          "groupBy":{"type":"string","enum":["weekday","halfHour"]}
        },"required":["operation"]}
        """;
    private static final String INSTRUCTIONS = """
        你为会议室管理员提取只读报表条件，只调用 queryUsageReport。所有日期输出 ISO YYYY-MM-DD，含首尾。
        一周是周一至周日，上周和上月是完整自然周和自然月。rank 用于房间使用率排名，最低用 asc。
        compare 用于同一房间两个时期的使用率变化，from/to 是目标期，baseFrom/baseTo 是基期。
        “它比上个月高多少”沿用上轮目标期，上个月为基期，room 填 previous。明确指定房间按原文填写名称或整数编号。
        peak 用于所有房间的预约热度，问哪天或周几用 weekday，问几点或哪个半小时用 halfHour。
        接续提问时沿用相关的已知条件；明确的新问题独立解析。缺少日期或房间时省略字段，由程序追问。
        仅在用户指定数量时填写 limit，单个最高或最低填 1。其他业务、个人明细、改写数据、无法用以上指标回答的问题用 unsupported。
        """;
    private final BookingStore store;
    private final BookingLanguageModel model;
    private final Map<String,Context> contexts = new ConcurrentHashMap<>();

    ReportAssistant(BookingStore store, BookingLanguageModel model) {
        this.store = store;
        this.model = model;
    }

    @Scheduled(fixedDelay=60000)
    void discardExpired() {
        Instant now = store.clock.instant();
        contexts.values().removeIf(c -> !now.isBefore(c.expires()));
    }

    static Query extract(BookingLanguageModel model, LocalDate today, Query previous, String message) {
        var input = new LinkedHashMap<String,Object>();
        input.put("previousQuery",previous);
        input.put("message",message);
        return model.call("queryUsageReport","提取统计问题的范围与指标",PARAMETERS,
                INSTRUCTIONS + "上海业务日期为 " + today,input,Query.class);
    }

    Reply chat(Accounts.User user, String id, String message) throws SQLException {
        user.requireAdmin();
        if (message == null || message.isBlank() || message.length() > 1000)
            throw new Problem(400,"请输入 1–1000 字的问题");
        Context previous = id == null ? null : contexts.get(id);
        if (id != null && (previous == null || !previous.owner().equals(user.name)
                || !store.clock.instant().isBefore(previous.expires())))
            throw new Problem(404,"CONVERSATION_EXPIRED","报表对话已失效，请重新提问");
        Query query = extract(model,LocalDate.now(store.clock),previous == null ? null : previous.query(),message);
        Integer focus = previous == null ? null : previous.focusRoom();
        Answer answer = answer(query,focus);
        // Each reply identifies an immutable turn, so parallel follow-ups cannot overwrite one another.
        String nextId = UUID.randomUUID().toString();
        contexts.put(nextId,new Context(user.name,store.clock.instant().plusSeconds(900),query,answer.focusRoom()));
        return new Reply(nextId,query,answer);
    }

    private static Answer note(String message, Integer focus) {
        return new Answer(message,List.of(),List.of(),null,focus,List.of());
    }

    private static Period period(String from, String to) {
        if (from == null || to == null) return null;
        try {
            LocalDate first = LocalDate.parse(from), last = LocalDate.parse(to);
            if (first.getYear() < 1000 || last.getYear() > 9999 || last.isBefore(first) || last.isAfter(first.plusDays(365)))
                throw new Problem(400,"每段统计日期须按先后顺序填写，且最多 366 天");
            return new Period(first,last);
        } catch (DateTimeParseException e) {
            throw new Problem(400,"请输入有效日期，格式为 YYYY-MM-DD");
        }
    }

    Answer answer(Query q, Integer focus) throws SQLException {
        if (q.operation() == null || !Set.of("rank","compare","peak").contains(q.operation()))
            return note("可以查询会议室使用率排名、同一会议室两期使用率变化，以及全体会议室的热门星期或时段。",null);
        int limit = q.limit() == null ? 5 : q.limit();
        if (limit < 1 || limit > 20) throw new Problem(400,"每次可展示 1 至 20 项");
        if (q.order() != null && !Set.of("asc","desc").contains(q.order())
                || q.groupBy() != null && !Set.of("weekday","halfHour").contains(q.groupBy()))
            throw new Problem(400,"排序或时段粒度无效");
        Period current = period(q.from(),q.to());
        if (current == null) return note("想查询哪段日期？例如“上周”或“11 月 1 日至 15 日”。",focus);
        boolean compare = "compare".equals(q.operation());
        Period base = compare ? period(q.baseFrom(),q.baseTo()) : null;
        if (compare && base == null) return note("要与哪段基期比较？例如“和上上周比”。",focus);
        return store.transaction(c -> {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            Reports.Totals totals = Reports.totals(c,current.from(),current.to());
            if (compare) {
                Integer room = resolve(q.room(),totals.labels,focus);
                if (room == null) return note("请指定要比较的会议室编号，或填写唯一的完整房间名称。",focus);
                return compare(current,totals,base,Reports.totals(c,base.from(),base.to()),room);
            }
            if ("peak".equals(q.operation())) return peaks(totals,"weekday".equals(q.groupBy()),limit);
            return ranking(current,totals,"asc".equals(q.order()),limit);
        });
    }

    private static Integer resolve(String room, Map<Integer,String> labels, Integer focus) {
        if ("previous".equals(room)) return focus != null && labels.containsKey(focus) ? focus : null;
        if (room == null) return null;
        var matches = labels.entrySet().stream().filter(e -> e.getKey().toString().equals(room)
                || e.getValue().equalsIgnoreCase(room.trim())).toList();
        return matches.size() == 1 ? matches.get(0).getKey() : null;
    }

    private static double percent(int[] counts) {
        return 100.0 * counts[0] / counts[1];
    }

    private static BigDecimal rounded(double value) {
        return BigDecimal.valueOf(value).setScale(2,RoundingMode.HALF_UP);
    }

    private static RoomRow row(Period period, Reports.Totals totals, int id) {
        int[] counts = totals.metrics.get(id);
        return new RoomRow(period.from().toString(),period.to().toString(),id,totals.labels.get(id),counts[0],
                counts[1],counts[1] == 0 ? null : rounded(percent(counts)));
    }

    private static Answer ranking(Period current, Reports.Totals totals, boolean ascending, int limit) {
        var eligible = new ArrayList<Integer>();
        var closed = new ArrayList<Integer>();
        totals.metrics.forEach((id,n) -> (n[1] == 0 ? closed : eligible).add(id));
        Comparator<Integer> byRate = Comparator.comparingDouble(id -> percent(totals.metrics.get(id)));
        eligible.sort((ascending ? byRate : byRate.reversed()).thenComparingInt(Integer::intValue));
        var rows = eligible.stream().limit(limit).map(id -> row(current,totals,id)).toList();
        if (rows.isEmpty()) return new Answer("该期间没有可用会议室，无法计算使用率。",rows,List.of(),null,null,closed);
        int first = eligible.get(0);
        boolean tied = eligible.size() > 1 && byRate.compare(first,eligible.get(1)) == 0;
        String message = "使用率" + (ascending ? "最低" : "最高") + "的是" + rows.get(0).roomName()
                + "（" + rows.get(0).utilizationPercent() + "%）" + (tied ? "，有并列，按房间编号展示。" : "。");
        return new Answer(message,rows,List.of(),null,tied ? null : first,closed);
    }

    private static Answer compare(Period current, Reports.Totals totals, Period base, Reports.Totals earlier, int room) {
        var baseline = row(base,earlier,room);
        var target = row(current,totals,room);
        BigDecimal change = null;
        String message = "至少一期没有可用分钟，无法计算使用率变化。";
        if (baseline.availableMinutes() > 0 && target.availableMinutes() > 0) {
            change = rounded(percent(totals.metrics.get(room)) - percent(earlier.metrics.get(room)));
            message = target.roomName() + (change.signum() == 0 ? "两期使用率持平（按两位小数）。" :
                    "的使用率比基期" + (change.signum() > 0 ? "上升 " : "下降 ") + change.abs() + " 个百分点。");
        }
        return new Answer(message,List.of(baseline,target),List.of(),change,room,List.of());
    }

    private static Answer peaks(Reports.Totals totals, boolean byDay, int limit) {
        Map<String,Integer> counts = new TreeMap<>();
        totals.peaks.forEach((key,n) -> counts.merge(byDay ? key.substring(0,1) : key,n,Integer::sum));
        var rows = counts.entrySet().stream().sorted(Map.Entry.<String,Integer>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey())).limit(limit).map(e -> {
                    String key = e.getKey();
                    return new PeakRow(Integer.parseInt(key.substring(0,1)),byDay ? null : key.substring(2),e.getValue());
                }).toList();
        if (rows.isEmpty()) return note("该期间没有计入使用率的预约。",null);
        PeakRow top = rows.get(0);
        String when = "周" + "一二三四五六日".charAt(top.weekday()-1) + (byDay ? "" : " " + top.start() + " 起的半小时");
        boolean tied = counts.values().stream().filter(n -> n == top.occupiedHalfHours()).count() > 1;
        return new Answer(when + (tied ? "并列最忙" : "最忙") + "，累计占用 " + top.occupiedHalfHours()
                + " 个房间半小时。",List.of(),rows,null,null,List.of());
    }
}
