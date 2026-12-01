package rooms;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import rooms.BookingLanguageModel.Criteria;
import rooms.ReportAssistant.Query;
import static org.assertj.core.api.Assertions.assertThat;

class ChineseAssistantEvalTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final LocalDateTime NOW = LocalDateTime.parse("2026-11-26T10:00");
    static final Clock CLOCK = Clock.fixed(NOW.atZone(BookingStore.ZONE).toInstant(), BookingStore.ZONE);
    record Sample(String id, String domain, String message, JsonNode previous, List<String> dialogue,
                  boolean full, Integer focusRoom, JsonNode expected, Set<String> ask) {
        Sample {
            dialogue = dialogue == null ? List.of() : List.copyOf(dialogue);
            ask = ask == null ? Set.of() : Set.copyOf(ask);
        }
        boolean booking() { return domain.equals("booking"); }
    }
    record Corpus(List<Sample> cases, String sha256) {}

    static Corpus load(String split) throws Exception {
        if (!Set.of("dev","holdout").contains(split)) throw new IllegalArgumentException("split must be dev or holdout");
        try (var stream = Objects.requireNonNull(ChineseAssistantEvalTest.class.getResourceAsStream("/ai-eval/"+split+".jsonl"))) {
            byte[] bytes = stream.readAllBytes();
            var cases = new ArrayList<Sample>();
            for (String line : new String(bytes,StandardCharsets.UTF_8).lines().toList())
                cases.add(JSON.readValue(line,Sample.class));
            return new Corpus(cases,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        }
    }

    static BookingStore fixture(boolean full) throws SQLException {
        var db = new BookingStore("jdbc:derby:memory:eval"+UUID.randomUUID()+";create=true",CLOCK);
        try(var c=db.open()) {
            Database.update(c,"INSERT INTO accounts(username,salt,verifier,is_admin) VALUES ('eval','-','-',0)");
        }
        if (full) db.transaction(c -> {
            // Fixture rooms have no available slots, so the assistant exercises its conflict path.
            Database.update(c,"UPDATE rooms SET enabled=0");
            return null;
        });
        return db;
    }

    record Observation(JsonNode actual, Set<String> asked, String prompt, String error) {}

    static Observation observe(Sample s, Object output, BookingStore db) throws SQLException {
        JsonNode actual = JSON.valueToTree(output);
        try {
            String prompt;
            if (s.booking()) {
                var reply = new BookingAssistant(db,null).offer(new Accounts.User("eval",false),(Criteria)output,List.of(),false);
                prompt = reply.message();
            } else {
                prompt = new ReportAssistant(db,null).answer((Query)output,s.focusRoom()).message();
            }
            Map<String,String> clues = Map.of("date","会议日期","start","几点开始","duration","会议时长","people","参会人数",
                    "flex","时间可以提前或推迟多少分钟","period","想查询哪段日期","baseline","要与哪段基期比较","room","请指定要比较的会议室");
            Set<String> asked = new TreeSet<>();
            clues.forEach((label,text) -> { if (prompt.contains(text)) asked.add(label); });
            return new Observation(actual,asked,prompt,null);
        } catch (Problem invalid) {
            return new Observation(actual,Set.of(),null,invalid.code);
        }
    }

    static Object typed(Sample s, JsonNode fields) throws IOException {
        if (fields == null) return null;
        return s.booking() ? JSON.treeToValue(fields,Criteria.class) : JSON.treeToValue(fields,Query.class);
    }

    static Object predict(BookingLanguageModel model, Sample s) throws IOException {
        Object previous = typed(s,s.previous());
        return s.booking() ? model.extract(NOW,(Criteria)previous,s.dialogue(),s.message())
                : ReportAssistant.extract(model,NOW.toLocalDate(),(Query)previous,s.message());
    }

    static Set<String> equipment(JsonNode fields) {
        Set<String> items = new TreeSet<>();
        fields.path("equipment").forEach(item -> items.add(item.asText().trim().toLowerCase(Locale.ROOT)));
        return items;
    }

    static ObjectNode canonical(Sample s, JsonNode fields) {
        ObjectNode n = fields.deepCopy();
        n.properties().stream().filter(e -> e.getValue().isNull()).map(Map.Entry::getKey).toList().forEach(n::remove);
        if (s.booking()) {
            n.set("equipment",JSON.valueToTree(equipment(n)));
            // With either bound explicit, the omitted opposite direction means zero.
            if (n.has("earlierMinutes") || n.has("laterMinutes")) {
                n.put("earlierMinutes",n.path("earlierMinutes").asInt());
                n.put("laterMinutes",n.path("laterMinutes").asInt());
            }
        } else {
            String op = n.path("operation").asText();
            if ("rank".equals(op) && !n.has("order")) n.put("order","desc");
            if (Set.of("rank","peak").contains(op) && !n.has("limit")) n.put("limit",5);
            if ("peak".equals(op) && !n.has("groupBy")) n.put("groupBy","halfHour");
        }
        return n;
    }

    static Set<String> relaxed(Sample s, JsonNode prediction) {
        var reasons = new TreeSet<String>();
        if (!s.booking() || prediction == null) return reasons;
        JsonNode gold = s.expected();
        if (!equipment(prediction).containsAll(equipment(gold))) reasons.add("equipment");
        for (String key : List.of("people","durationMinutes"))
            if (gold.hasNonNull(key) && prediction.hasNonNull(key) && prediction.get(key).asInt()<gold.get(key).asInt())
                reasons.add(key);
        if (gold.hasNonNull("date") && prediction.hasNonNull("date") &&
                !gold.get("date").equals(prediction.get("date"))) reasons.add("date");
        int offset = 0;
        if (gold.hasNonNull("start") && prediction.hasNonNull("start")) {
            try {
                offset = (LocalTime.parse(prediction.get("start").asText()).toSecondOfDay()
                        - LocalTime.parse(gold.get("start").asText()).toSecondOfDay())/60;
            } catch (DateTimeException invalidTime) {
                // Invalid starts are rejected by the production validator and counted as errors.
                return reasons;
            }
        }
        if (offset - prediction.path("earlierMinutes").asInt() < -gold.path("earlierMinutes").asInt()
                || offset + prediction.path("laterMinutes").asInt() > gold.path("laterMinutes").asInt())
            reasons.add("timeWindow");
        return reasons;
    }

    record Score(String id, String domain, String message, JsonNode expected, JsonNode actual,
                 Set<String> expectedAsk, Set<String> actualAsk, String prompt, boolean exact,
                 boolean correctClarification, Set<String> relaxedFields, String error) {}
    static Score score(Sample s, Observation obs) {
        boolean valid = obs.error()==null;
        boolean exact = valid && canonical(s,s.expected()).equals(canonical(s,obs.actual()));
        return new Score(s.id(),s.domain(),s.message(),s.expected(),obs.actual(),s.ask(),obs.asked(),obs.prompt(),
                exact,valid && s.ask().equals(obs.asked()),relaxed(s,obs.actual()),obs.error());
    }
    record Rate(long hits,long total,Double percent) {}
    static Rate rate(long hits,long total) {
        return new Rate(hits,total,total==0 ? null : Math.round(10000.0*hits/total)/100.0);
    }
    record Metrics(Rate exactMatch, Rate acceptedToolCall, Map<String,Rate> bookingFields,
                   Rate clarificationRecall, long unnecessaryClarifications,
                   long hardConstraintRelaxedCases, long bookingCases, long errors) {}
    static Metrics metrics(List<Score> results) {
        var needed = results.stream().filter(s -> !s.expectedAsk().isEmpty()).toList();
        var bookings = results.stream().filter(s -> s.domain().equals("booking")).toList();
        Map<String,Rate> fields = new LinkedHashMap<>();
        for (String field : List.of("date","start","durationMinutes","people","equipment")) {
            long hits = bookings.stream().filter(s -> s.actual()!=null && ("equipment".equals(field)
                    ? equipment(s.expected()).equals(equipment(s.actual()))
                    : s.expected().path(field).asText("").equals(s.actual().path(field).asText("")))).count();
            fields.put(field,rate(hits,bookings.size()));
        }
        return new Metrics(rate(results.stream().filter(Score::exact).count(),results.size()),
                rate(results.stream().filter(s -> s.actual()!=null).count(),results.size()),fields,
                rate(needed.stream().filter(Score::correctClarification).count(),needed.size()),
                results.stream().filter(s -> s.expectedAsk().isEmpty() && !s.actualAsk().isEmpty()).count(),
                results.stream().filter(s -> !s.relaxedFields().isEmpty()).count(),
                results.stream().filter(s -> s.domain().equals("booking")).count(),
                results.stream().filter(s -> s.error()!=null).count());
    }

    @Test void offlineLabelsReachExpectedProductionBranches() throws Exception {
        var available = fixture(false);
        var unavailable = fixture(true);
        Set<String> ids = new HashSet<>(), messages = new HashSet<>();
        for (String split : List.of("dev","holdout")) {
            var cases = load(split).cases();
            assertThat(cases).hasSize(split.equals("dev") ? 40 : 10);
            for (Sample s : cases) {
                assertThat(ids.add(s.id())).as(s.id()).isTrue();
                assertThat(messages.add(s.message())).as(s.message()).isTrue();
                assertThat(s.domain()).isIn("booking","report");
                typed(s,s.previous());
                var obs = observe(s,typed(s,s.expected()),s.full() ? unavailable : available);
                Score result = score(s,obs);
                assertThat(result.error()).as(s.id()).isNull();
                assertThat(result.actualAsk()).as(s.id()).isEqualTo(s.ask());
                assertThat(result.exact()).as(s.id()).isTrue();
                assertThat(result.relaxedFields()).as(s.id()).isEmpty();
            }
        }
    }

    @Test void scorerDetectsSilentRelaxationAndMissedClarification() throws Exception {
        Sample s = load("dev").cases().stream().filter(x -> x.id().equals("D09")).findFirst().orElseThrow();
        var wrong = s.expected().deepCopy();
        ((ObjectNode)wrong).put("people",2).put("laterMinutes",60).remove("equipment");
        Score mistake = score(s,new Observation(wrong,Set.of(),"",null));
        Score failure = score(s,new Observation(null,Set.of(),null,"AI_UNAVAILABLE"));
        var totals = metrics(List.of(mistake,failure));
        assertThat(mistake.relaxedFields()).containsExactlyInAnyOrder("people","equipment","timeWindow");
        assertThat(totals.exactMatch()).isEqualTo(rate(0,2));
        assertThat(totals.acceptedToolCall()).isEqualTo(rate(1,2));
        assertThat(totals.bookingFields().get("people")).isEqualTo(rate(0,2));
        assertThat(totals.clarificationRecall()).isEqualTo(rate(0,2));
        assertThat(totals.hardConstraintRelaxedCases()).isEqualTo(1);
        assertThat(totals.errors()).isEqualTo(1);
    }

    static List<Score> evaluate(BookingLanguageModel model, Corpus corpus) throws Exception {
        var available = fixture(false);
        var unavailable = fixture(true);
        var scores = new ArrayList<Score>();
        for (Sample s : corpus.cases()) {
            Observation obs;
            try {
                obs = observe(s,predict(model,s),s.full() ? unavailable : available);
            } catch (Problem failedCall) {
                obs = new Observation(null,Set.of(),null,failedCall.code);
            }
            scores.add(score(s,obs));
        }
        return scores;
    }

    static Path writeReport(Path dir, String split, Corpus corpus, String name, URI endpoint, List<Score> scores) throws IOException {
        Path file = Files.createTempFile(Files.createDirectories(dir),split+"-",".json");
        JSON.writerWithDefaultPrettyPrinter().writeValue(file.toFile(),Map.of("mode","live","split",split,
                "model",name,"providerHost",endpoint.getHost(),"businessTime",NOW.toString(),"zone",BookingStore.ZONE.toString(),
                "runAt",Instant.now().toString(),"corpusSha256",corpus.sha256(),"metrics",metrics(scores),"cases",scores));
        return file;
    }

    @Test void reportPreservesFailureEvidence(@org.junit.jupiter.api.io.TempDir Path temp) throws Exception {
        var data = load("dev");
        Sample sample = data.cases().get(0);
        var model = org.mockito.Mockito.mock(BookingLanguageModel.class);
        var wrong = new Criteria("2026-11-27","14:00",60,4,List.of(),0,30);
        org.mockito.Mockito.when(model.extract(NOW,null,List.of(),sample.message())).thenReturn(wrong);
        var scores = evaluate(model,new Corpus(List.of(sample),data.sha256()));
        var file = writeReport(temp,"dev",data,"test-model",URI.create("http://localhost"),scores);
        var report = JSON.readTree(file.toFile());
        assertThat(report.at("/metrics/exactMatch/hits").intValue()).isZero();
        assertThat(report.at("/metrics/hardConstraintRelaxedCases").intValue()).isEqualTo(1);
        assertThat(report.at("/metrics/clarificationRecall/percent").isNull()).isTrue();
        assertThat(report.at("/cases/0/id").asText()).isEqualTo(sample.id());
        assertThat(report.at("/cases/0/actual/people").intValue()).isEqualTo(4);
        assertThat(report.at("/cases/0/expected/people").intValue()).isEqualTo(8);
    }

    @Test
    @EnabledIfEnvironmentVariable(named="ROOMBOOK_AI_LIVE_EVAL",matches="1")
    void evaluateConfiguredModel() throws Exception {
        String split = System.getenv().getOrDefault("ROOMBOOK_AI_EVAL_SPLIT","dev");
        var corpus = load(split);
        String key = System.getenv().getOrDefault("DASHSCOPE_API_KEY","");
        assertThat(!key.isBlank()).as("请在服务进程环境中设置 DASHSCOPE_API_KEY").isTrue();
        String name = System.getenv().getOrDefault("ROOMBOOK_AI_MODEL","qwen-plus");
        var endpoint = URI.create(System.getenv().getOrDefault("ROOMBOOK_AI_ENDPOINT",
                "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"));
        var scores = evaluate(new BookingLanguageModel(JSON,endpoint,key,name),corpus);
        Path file = writeReport(Path.of("target","ai-eval"),split,corpus,name,endpoint,scores);
        Metrics summary = metrics(scores);
        System.out.println(summary+" -> "+file.toAbsolutePath());
        assertThat(summary.errors()).as("调用或业务校验失败，见 %s",file).isZero();
    }
}
