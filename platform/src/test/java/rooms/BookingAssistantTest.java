package rooms;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class BookingAssistantTest {
    final ObjectMapper json=new ObjectMapper();
    final AtomicReference<JsonNode> lastRequest=new AtomicReference<>();
    HttpServer provider;
    String arguments="{}", function="searchAvailableRooms";
    BookingStore store;
    MockMvc api;
    static final String DAY="2030-06-04";

    @BeforeEach void setup() throws Exception {
        provider=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        provider.createContext("/",x -> {
            lastRequest.set(json.readTree(x.getRequestBody()));
            var tool=Map.of("function",Map.of("name",function,"arguments",arguments));
            byte[] data=json.writeValueAsBytes(Map.of("choices",List.of(Map.of("message",Map.of("tool_calls",List.of(tool))))));
            x.sendResponseHeaders(200,data.length);
            try(var out=x.getResponseBody()){out.write(data);}
        });
        provider.start();
        store=new BookingStore("jdbc:derby:memory:ai"+UUID.randomUUID()+";create=true",
                Clock.fixed(Instant.parse("2030-06-03T02:00:00Z"),BookingStore.ZONE));
        var accounts=new Accounts(store);
        accounts.saveSession("admin1",new Accounts.User("admin1",true));
        accounts.saveSession("admin2",new Accounts.User("admin2",true));
        for(String name:List.of("alice","bobby")){
            accounts.register(name,"test-password");
            accounts.saveSession(name,new Accounts.User(name,false));
        }
        var model=new BookingLanguageModel(json,URI.create("http://127.0.0.1:"+provider.getAddress().getPort()),"fake","test-model");
        api=MockMvcBuilders.standaloneSetup(new AssistantController(new BookingAssistant(store,model),accounts,
                new ReportAssistant(store,model))).build();
    }
    @AfterEach void stop(){provider.stop(0);}
    JsonNode report(String token,String id,String question,Map<String,?> query,int expected) throws Exception {
        function="queryUsageReport";
        arguments=json.writeValueAsString(query);
        var body=new HashMap<String,String>();
        body.put("message",question);
        if(id!=null) body.put("conversationId",id);
        var req=post("/api/admin/assistant/reports").contentType("application/json").content(json.writeValueAsBytes(body));
        if(token!=null) req.header("Authorization","Bearer "+token);
        var response=api.perform(req).andExpect(status().is(expected)).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).path("data");
    }

    @Test void weightedRankingThenCompareAcrossWeekBoundary() throws Exception {
        store.transaction(c -> {
            Database.update(c,"UPDATE rooms SET enabled=0 WHERE id=3");
            Database.update(c,"INSERT INTO day_override VALUES (1,DATE('2030-06-02'),540,570)");
            for (String day : List.of("2030-06-02","2030-06-03"))
                Database.update(c,"INSERT INTO bookings(id,room,booked_day,first_min,last_min,holder,owner_name) VALUES (?,1,?,540,?,'private-holder','alice')",
                        UUID.randomUUID().toString(),java.sql.Date.valueOf(day),day.endsWith("02")?570:600);
            return null;
        });
        var rank=Map.of("operation","rank","from","2030-06-02","to","2030-06-03");
        var first=report("admin1",null,"昨天和今天哪间房使用率最高？",rank,200);
        var answer=first.path("answer");
        var row=answer.path("rooms").get(0);
        assertThat(row.path("roomId").asInt()).isEqualTo(1);
        assertThat(row.path("bookedMinutes").asInt()).isEqualTo(90);
        assertThat(row.path("availableMinutes").asInt()).isEqualTo(570);
        assertThat(row.path("utilizationPercent").asDouble()).isEqualTo(15.79);
        assertThat(answer.path("noCapacity").toString()).isEqualTo("[3]");
        var compare=Map.of("operation","compare","room","previous","from","2030-06-02","to","2030-06-03",
                "baseFrom","2030-06-02","baseTo","2030-06-02");
        String id=first.path("conversationId").asText();
        report("admin2",id,"它和昨天比呢？",compare,404);
        var change=report("admin1",id,"它和昨天比呢？",compare,200).path("answer");
        assertThat(change.path("changePoints").asDouble()).isEqualTo(-84.21);
        assertThat(change.path("rooms").size()).isEqualTo(2);
        assertThat(lastRequest.get().toString()).contains("previousQuery","queryUsageReport","2030-06-03")
                .doesNotContain("15.79","private-holder","alice","bookedMinutes");

        var peak=Map.of("operation","peak","groupBy","weekday","from","2030-06-02","to","2030-06-03");
        var peakRow=report("admin1",null,"这两天周几最忙？",peak,200).path("answer").path("peaks").get(0);
        assertThat(peakRow.path("weekday").asInt()).isEqualTo(1);
        assertThat(peakRow.path("occupiedHalfHours").asInt()).isEqualTo(2);
        var slots=new HashMap<>(peak);
        slots.put("groupBy","halfHour");
        var busiest=report("admin1",null,"哪个半小时最忙？",slots,200).path("answer");
        assertThat(busiest.path("message").asText()).contains("并列");
        assertThat(busiest.path("peaks").get(0).path("start").asText()).isEqualTo("09:00");
    }

    @Test void reportAuthorizationClarificationAndMissingCapacity() throws Exception {
        var rank=Map.of("operation","rank","from","2030-06-02","to","2030-06-03","limit",1);
        report(null,null,"上周最忙的会议室",rank,401);
        report("alice",null,"上周最忙的会议室",rank,403);
        assertThat(lastRequest.get()).isNull();
        var first=report("admin1",null,"哪间最忙？",Map.of("operation","rank"),200);
        assertThat(first.path("answer").path("message").asText()).contains("日期");
        var tied=report("admin1",first.path("conversationId").asText(),"昨天和今天",rank,200);
        assertThat(tied.path("answer").path("focusRoom").isNull()).isTrue();
        var compare=new HashMap<String,String>(Map.of("operation","compare","room","previous","from","2030-06-03",
                "to","2030-06-03","baseFrom","2030-06-02","baseTo","2030-06-02"));
        var unknown=report("admin1",tied.path("conversationId").asText(),"它和昨天比呢？",compare,200);
        assertThat(unknown.path("answer").path("message").asText()).contains("指定");
        store.transaction(c -> {Database.update(c,"INSERT INTO holidays(booked_day) VALUES (DATE('2030-06-02'))");return null;});
        compare.put("room","Cedar");
        var chosen=report("admin1",unknown.path("conversationId").asText(),"Cedar",compare,200).path("answer");
        assertThat(chosen.path("rooms").get(0).path("utilizationPercent").isNull()).isTrue();
        assertThat(chosen.path("changePoints").isNull()).isTrue();
        compare.put("to","2032-06-03");
        report("admin1",null,"统计两年",compare,400);
    }
    JsonNode postJson(String path,String token,Map<String,?> body,int expected) throws Exception {
        var req=post("/api/assistant/"+path).contentType("application/json").content(json.writeValueAsBytes(body));
        if(token!=null) req.header("Authorization","Bearer "+token);
        String result=api.perform(req).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        return json.readTree(result);
    }
    void extracted(Integer people,String start) throws Exception {
        var fields=new HashMap<String,Object>();
        fields.put("date",DAY); fields.put("equipment",List.of("projector"));fields.put("durationMinutes",60);
        if(people!=null)fields.put("people",people);
        if(start!=null)fields.put("start",start);
        arguments=json.writeValueAsString(fields);
    }
    @Test void clarifyThenConfirmWithLiveConflictAndReplay() throws Exception {
        extracted(6,null);
        JsonNode first=postJson("messages","alice",Map.of("message","明天下午，6人，要投影，开一小时"),200).get("data");
        assertThat(first.get("state").asText()).isEqualTo("CLARIFY");
        assertThat(first.get("message").asText()).contains("几点开始");
        extracted(6,"14:00");
        String old=first.get("draftId").asText();
        JsonNode offer=postJson("messages","alice",Map.of("draftId",old,"message","两点"),200).get("data");
        assertThat(lastRequest.get().path("messages").get(1).path("content").asText()).contains("明天下午","两点","previousCriteria");
        assertThat(store.query("SELECT id FROM bookings")).isEmpty();
        String draft=offer.get("draftId").asText();
        int room=offer.get("rooms").get(0).get("id").asInt();
        postJson("confirm","alice",Map.of("draftId",old,"room",room),404);
        postJson("confirm","bobby",Map.of("draftId",draft,"room",room),404);
        postJson("confirm","alice",Map.of("draftId",draft,"room",9999),400);
        store.book(new Accounts.User("bobby",false),room,new BookingStore.Window(LocalDate.parse(DAY),840,900),"projector",6);
        var refreshed=postJson("confirm","alice",Map.of("draftId",draft,"room",room),409).get("data");
        assertThat(refreshed.get("state").asText()).isEqualTo("CHOICES");
        int other=refreshed.get("rooms").get(0).get("id").asInt();
        assertThat(other).isNotEqualTo(room);
        var confirm=Map.of("draftId",refreshed.get("draftId").asText(),"room",other);
        JsonNode booked=postJson("confirm","alice",confirm,200).get("data");
        assertThat(booked.get("bookingId").asText()).isNotBlank();
        assertThat(postJson("confirm","alice",confirm,200).get("data")).isEqualTo(booked);
        assertThat(store.query("SELECT id FROM bookings WHERE owner_name='alice'")).hasSize(1);
    }
    void blockOriginalTime() throws Exception {
        for(int room:List.of(2,3))
            store.book(new Accounts.User("bobby",false),room,new BookingStore.Window(LocalDate.parse(DAY),840,870),"projector",8);
    }

    void flexible(int earlier,int later) throws Exception {
        extracted(8,"14:00");
        var fields=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(arguments);
        arguments=json.writeValueAsString(fields.put("earlierMinutes",earlier).put("laterMinutes",later));
    }

    @Test void recommendThenRecheckTheExactSelectedAlternative() throws Exception {
        blockOriginalTime();
        extracted(8,"14:00");
        var empty=postJson("messages","alice",Map.of("message","明天两点，8人，投影，一小时"),200).path("data");
        assertThat(empty.path("alternatives").isEmpty()).isTrue();
        assertThat(empty.path("message").asText()).contains("提前或推迟");
        flexible(0,60);
        var offer=postJson("messages","alice",Map.of("draftId",empty.path("draftId").asText(),"message","最多晚一小时"),200).path("data");
        String draft=offer.path("draftId").asText();
        var options=offer.path("alternatives");
        assertThat(offer.path("state").asText()).isEqualTo("ALTERNATIVES");
        assertThat(options.size()).isEqualTo(3);
        assertThat(options.get(0).at("/room/id").asInt()).isEqualTo(2);
        assertThat(options.get(0).path("start").asText()).isEqualTo("14:30");
        assertThat(options.get(1).at("/room/id").asInt()).isEqualTo(3);
        assertThat(options.get(2).path("start").asText()).isEqualTo("15:00");
        postJson("confirm","alice",Map.of("draftId",draft,"room",2),400);
        postJson("confirm","alice",Map.of("draftId",draft,"room",2,"start","13:30"),400);
        store.book(new Accounts.User("bobby",false),2,new BookingStore.Window(LocalDate.parse(DAY),870,900),"projector",8);
        var refreshed=postJson("confirm","alice",Map.of("draftId",draft,"room",2,"start","14:30"),409).path("data");
        assertThat(refreshed.at("/alternatives/0/room/id").asInt()).isEqualTo(3);
        String next=refreshed.path("draftId").asText();
        var chosen=Map.of("draftId",next,"room",3,"start","14:30");
        var receipt=postJson("confirm","alice",chosen,200).path("data");
        assertThat(receipt.at("/criteria/start").asText()).isEqualTo("14:30");
        assertThat(postJson("confirm","alice",chosen,200).path("data")).isEqualTo(receipt);
        postJson("confirm","alice",Map.of("draftId",next,"room",3,"start","15:00"),409);
        assertThat(store.query("SELECT room,first_min,last_min,attendees,needs FROM bookings WHERE owner_name='alice'"))
                .singleElement().satisfies(r -> assertThat(r).containsExactly("3","870","930","8","projector"));
    }

    @Test void respectDirectionMaintenanceAndSameDay() throws Exception {
        flexible(60,0);
        assertThat(postJson("messages","alice",Map.of("message","最多提前一小时"),200).at("/data/state").asText()).isEqualTo("CHOICES");
        blockOriginalTime();
        store.addMaintenance(new Accounts.User("admin1",true),2,new BookingStore.Window(LocalDate.parse(DAY),780,810),"维修");
        var early=postJson("messages","alice",Map.of("message","最多提前一小时"),200).at("/data/alternatives");
        assertThat(early.size()).isEqualTo(1);
        assertThat(early.get(0).path("shiftMinutes").asInt()).isEqualTo(-60);
        assertThat(early.get(0).at("/room/id").asInt()).isEqualTo(3);
        flexible(0,29);
        assertThat(postJson("messages","alice",Map.of("message","最多晚29分钟"),200).at("/data/state").asText()).isEqualTo("EMPTY");
        flexible(0,1440);
        var late=(com.fasterxml.jackson.databind.node.ObjectNode)json.readTree(arguments);
        arguments=json.writeValueAsString(late.put("start","23:00"));
        assertThat(postJson("messages","alice",Map.of("message","仅当天可推迟"),200).at("/data/state").asText()).isEqualTo("EMPTY");
    }

    @Test void restartRecoversOriginalAlternativeEvenAfterReschedule() throws Exception {
        blockOriginalTime();
        flexible(0,60);
        var offer=postJson("messages","alice",Map.of("message","最多晚一小时"),200).path("data");
        String id=offer.path("draftId").asText();
        var chosen=Map.of("draftId",id,"room",2,"start","14:30");
        var original=postJson("confirm","alice",chosen,200).path("data");
        var user=new Accounts.User("alice",false);
        store.reschedule(user,original.path("bookingId").asText(),null,2,
                new BookingStore.Window(LocalDate.parse(DAY),960,1020),8);
        // A fresh service with an empty draft map, no model and a clock beyond the draft TTL.
        var restarted=new BookingAssistant(new BookingStore(store.url,Clock.offset(store.clock,Duration.ofHours(1))),null);
        assertThat(json.valueToTree((Object)restarted.confirm(user,id,2,"14:30")).toString()).isEqualTo(original.toString());
        assertThatThrownBy(()->restarted.confirm(user,id,2,null)).isInstanceOfSatisfying(Problem.class,e->assertThat(e.status).isEqualTo(409));
        assertThatThrownBy(()->restarted.confirm(user,id,3,"14:30")).isInstanceOfSatisfying(Problem.class,e->assertThat(e.status).isEqualTo(409));
        assertThatThrownBy(()->restarted.confirm(new Accounts.User("bobby",false),id,2,"14:30"))
                .isInstanceOfSatisfying(Problem.class,e->assertThat(e.status).isEqualTo(404));
    }

    @Test void failedReceiptInsertRollsBackBookingAndLeavesDraftRetryable() throws Exception {
        extracted(8,"14:00");
        var offer=postJson("messages","alice",Map.of("message","明天两点开会"),200).path("data");
        var choice=Map.of("draftId",offer.path("draftId").asText(),"room",2);
        store.transaction(c->Database.update(c,"ALTER TABLE assistant_receipts ADD CONSTRAINT reject_receipt CHECK(room<0)"));
        postJson("confirm","alice",choice,503);
        for(String table:List.of("assistant_receipts","bookings","slots","notices"))
            assertThat(store.query("SELECT * FROM "+table)).isEmpty();
        store.transaction(c->Database.update(c,"ALTER TABLE assistant_receipts DROP CONSTRAINT reject_receipt"));
        assertThat(postJson("confirm","alice",choice,200).at("/data/bookingId").asText()).isNotBlank();
    }

    @Test void handlesEmptySearchRevisionsAndInvalidToolCalls() throws Exception {
        postJson("messages",null,Map.of("message","查会议室"),401);
        assertThat(lastRequest.get()).isNull();
        extracted(100,"14:00");
        JsonNode empty=postJson("messages","alice",Map.of("message","100人"),200).get("data");
        assertThat(empty.get("state").asText()).isEqualTo("EMPTY");
        extracted(8,"14:00");
        var revised=postJson("messages","alice",Map.of("draftId",empty.get("draftId").asText(),"message","改成八个人"),200).get("data");
        assertThat(revised.get("rooms").size()).isPositive();
        extracted(8,"14:13");
        postJson("messages","alice",Map.of("message","14:13"),400);
        function="createBooking";
        postJson("messages","alice",Map.of("message","直接预订"),502);
        assertThat(store.query("SELECT id FROM bookings")).isEmpty();
    }
}
