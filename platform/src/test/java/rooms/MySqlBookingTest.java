package rooms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "ROOMBOOK_MYSQL_TEST_URL", matches = "jdbc:mysql:.+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "spring.datasource.url=${ROOMBOOK_MYSQL_TEST_URL}",
    "roombook.jobs.enabled=false"
})
class MySqlBookingTest {
    @LocalServerPort private int port;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private Accounts accounts;
    @Autowired private BookingStore store;
    @MockitoBean private BookingLanguageModel model;
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void adminReportReadsMySqlThroughThePlatformRoute() throws Exception {
        var page=send("GET","/assistant/reports",null,null);
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("管理员报表问答");
        String day="2031-02-11";
        var query=new ReportAssistant.Query("rank",day,day,null,null,null,null,3,null);
        when(model.call(eq("queryUsageReport"),anyString(),anyString(),anyString(),any(),eq(ReportAssistant.Query.class))).thenReturn(query);
        String admin="it_"+UUID.randomUUID().toString().replace("-","");
        accounts.register(admin,"room-test-password");
        jdbc.update("UPDATE accounts SET is_admin=1 WHERE username=?",admin);
        String token=accounts.login(admin,"room-test-password","local");
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/admin/assistant/reports"))
                .header("Authorization","Bearer "+token).header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(java.util.Map.of("message","2031年2月11日使用率排名")))).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        var first=json.readTree(response.body()).at("/data/answer/rooms/0");
        assertThat(first.path("availableMinutes").asInt()).isEqualTo(540);
        assertThat(first.path("from").asText()).isEqualTo(day);
    }

    @Test
    void assistantPageAndProtectedRouteAreAvailable() throws Exception {
        var page=send("GET","/assistant",null,null);
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("RoomBook 预约助手");
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/assistant/messages"))
                .header("Content-Type","application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"明天开会\"}")).build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void concurrentRequestsCommitExactlyOneBooking() throws Exception {
        LocalDate date = LocalDate.now(BookingStore.ZONE).plusDays(3);
        String form = window(date, "10:00", "11:00");
        List<String> tokens = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            tokens.add(registerAndLogin());
        }

        List<CompletableFuture<HttpResponse<String>>> pending = new ArrayList<>();
        for (String token : tokens) {
            pending.add(http.sendAsync(request("POST", "/api/bookings", token, form),
                HttpResponse.BodyHandlers.ofString()));
        }
        List<String> winners = new ArrayList<>();
        String winnerToken = null;
        for (int i = 0; i < pending.size(); i++) {
            HttpResponse<String> response = pending.get(i).get();
            if (response.statusCode() == 201) {
                winners.add(json.readTree(response.body()).path("data").path("id").asText());
                winnerToken = tokens.get(i);
            } else {
                assertThat(response.statusCode()).isEqualTo(409);
                assertThat(json.readTree(response.body()).path("code").asText()).isEqualTo("SLOT_CONFLICT");
            }
        }
        assertThat(winners).hasSize(1);
        String winner = winners.get(0);
        assertThat(jdbc.queryForList(
            "SELECT id FROM bookings WHERE room=1 AND booked_day=? AND status='CONFIRMED'", String.class, date
        )).containsExactly(winner);
        assertThat(slots(winner)).containsExactly(600, 630);
        data("POST", "/api/bookings/" + winner + "/cancel", winnerToken, "", 200);
    }

    @Test
    void failedRescheduleRollsBackBothWindowsAndCancelReleasesSlots() throws Exception {
        LocalDate date = LocalDate.now(BookingStore.ZONE).plusDays(4);
        String token = registerAndLogin();
        String id = data("POST", "/api/bookings", token, window(date, "10:00", "11:00"), 201).get("id").asText();
        String blocker = data("POST", "/api/bookings", token, window(date, "11:30", "12:00"), 201).get("id").asText();
        String move = "/api/bookings/" + id;
        String newWindow = window(date, "11:00", "12:00");
        HttpResponse<String> failed = send("PUT", move, token, newWindow);
        assertThat(failed.statusCode()).isEqualTo(409);
        assertThat(json.readTree(failed.body()).get("code").asText()).isEqualTo("SLOT_CONFLICT");
        assertThat(slots(id)).containsExactly(600, 630);
        assertThat(slots(blocker)).containsExactly(690);
        assertThat(jdbc.queryForObject("SELECT first_min FROM bookings WHERE id=?", Integer.class, id)).isEqualTo(600);

        data("POST", "/api/bookings/" + blocker + "/cancel", token, "", 200);
        data("PUT", move, token, newWindow, 200);
        assertThat(slots(id)).containsExactly(660, 690);
        data("POST", move + "/cancel", token, "", 200);
        assertThat(slots(id)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM bookings WHERE id=?", String.class, id)).isEqualTo("CANCELLED");
        JsonNode available = data("GET", "/api/availability?date=" + date
            + "&start=11:00&end=12:00&equipment=whiteboard", token, null, 200);
        assertThat(available.get(0).get("id").asInt()).isEqualTo(1);
    }

    private HttpRequest assistantRequest(String path,String token,java.util.Map<String,?> body) throws Exception {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/assistant/"+path))
                .timeout(Duration.ofSeconds(15)).header("Authorization","Bearer "+token)
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
    }

    @Test void twoEmployeesConfirmSameAlternative() throws Exception {
        LocalDate date=LocalDate.now(BookingStore.ZONE).plusDays(6);
        data("POST","/api/bookings",registerAndLogin(),"room=3&attendees=8&date="+date+"&start=14:00&end=14:30",201);
        var criteria=new BookingLanguageModel.Criteria(date.toString(),"14:00",30,8,List.of("camera"),0,60);
        when(model.extract(any(),isNull(),anyList(),anyString())).thenReturn(criteria);
        var confirmations=new ArrayList<HttpRequest>();
        for(int i=0;i<2;i++) {
            String token=registerAndLogin();
            var question=assistantRequest("messages",token,java.util.Map.of("message","两点开半小时，需要摄像头，最多晚一小时"));
            var offer=http.send(question,HttpResponse.BodyHandlers.ofString());
            assertThat(offer.statusCode()).as(offer.body()).isEqualTo(200);
            var draft=json.readTree(offer.body()).path("data");
            assertThat(draft.at("/alternatives/0/start").asText()).isEqualTo("14:30");
            confirmations.add(assistantRequest("confirm",token,java.util.Map.of("draftId",draft.path("draftId").asText(),"room",3,"start","14:30")));
        }
        var pending=confirmations.stream().map(r->http.sendAsync(r,HttpResponse.BodyHandlers.ofString())).toList();
        var responses=pending.stream().map(CompletableFuture::join).toList();
        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200,409);
        var refreshed=responses.stream().filter(r->r.statusCode()==409).findFirst().orElseThrow();
        assertThat(json.readTree(refreshed.body()).at("/data/alternatives/0/start").asText()).isEqualTo("15:00");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bookings WHERE room=3 AND booked_day=? AND first_min=870",
                Integer.class,date)).isEqualTo(1);
    }

    @Test void waitlistMatchesWholeWindowAndOnlyOneEmployeeWins() throws Exception {
        String path="/api/waitlist";
        String date=LocalDate.now(BookingStore.ZONE).plusDays(8).toString();
        String room="room=3&attendees=8&equipment=camera&date="+date;
        String hour=room+"&start=13:00&end=14:00";
        String host=registerAndLogin(), alice=registerAndLogin(), bob=registerAndLogin();
        String first=data("POST","/api/bookings",host,room+"&start=13:00&end=13:30",201).path("id").asText();
        String second=data("POST","/api/bookings",host,room+"&start=13:30&end=14:00",201).path("id").asText();
        var tokens=List.of(alice,bob);
        var ids=new ArrayList<String>();
        for(String token:tokens) {
            String id=data("POST",path,token,hour,200).path("id").asText();
            assertThat(data("POST",path,token,hour,200).path("id").asText()).isEqualTo(id);
            ids.add(id);
        }
        assertThat(send("POST",path+"/cancel",alice,"id="+ids.get(1)).statusCode()).isEqualTo(404);
        String cancelled=data("POST",path,host,hour,200).path("id").asText();
        data("POST",path+"/cancel",host,"id="+cancelled,200);
        data("POST","/api/bookings/"+first+"/cancel",host,"",200);
        store.waitlist.scan();
        assertThat(data("GET",path,alice,null,200).at("/0/state").asText()).isEqualTo("WAITING");
        assertThat(data("GET","/api/notifications",alice,null,200).size()).isZero();
        data("PUT","/api/bookings/"+second,host,room+"&start=15:00&end=15:30",200);
        store.waitlist.scan();
        store.waitlist.scan();
        assertThat(data("GET",path,host,null,200).size()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notices WHERE waitlist_id=?",Integer.class,cancelled)).isZero();
        for(int i=0;i<2;i++) {
            var notices=data("GET","/api/notifications",tokens.get(i),null,200);
            assertThat(notices.size()).isEqualTo(1);
            assertThat(notices.at("/0/waitlistId").asText()).isEqualTo(ids.get(i));
            assertThat(notices.at("/0/kind").asText()).isEqualTo("WAITLIST_AVAILABLE");
            assertThat(data("GET",path,tokens.get(i),null,200).at("/0/state").asText()).isEqualTo("NOTIFIED");
        }
        var pending=new ArrayList<CompletableFuture<HttpResponse<String>>>();
        for(int i=0;i<2;i++)
            pending.add(http.sendAsync(request("POST",path+"/confirm",tokens.get(i),"id="+ids.get(i)+"&room=3"),
                    HttpResponse.BodyHandlers.ofString()));
        var responses=pending.stream().map(CompletableFuture::join).toList();
        assertThat(responses).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(200,409);
        int winner=responses.get(0).statusCode()==200 ? 0 : 1, loser=1-winner;
        String booking=json.readTree(responses.get(winner).body()).at("/data/id").asText();
        assertThat(data("POST",path+"/confirm",tokens.get(winner),"id="+ids.get(winner)+"&room=3",200).path("id").asText()).isEqualTo(booking);
        assertThat(json.readTree(responses.get(loser).body()).path("code").asText()).isEqualTo("WAITLIST_REARMED");
        assertThat(slots(booking)).containsExactly(780,810);
        data("POST","/api/bookings/"+booking+"/cancel",tokens.get(winner),"",200);
        store.waitlist.scan();
        assertThat(data("GET",path,tokens.get(loser),null,200).at("/0/state").asText()).isEqualTo("NOTIFIED");
    }

    @Test void concurrentRetriesForOneDraftReturnOneReceipt() throws Exception {
        String token=registerAndLogin();
        String date=LocalDate.now(BookingStore.ZONE).plusDays(9).toString();
        var criteria=new BookingLanguageModel.Criteria(date,"11:00",60,8,List.of("projector"),null,null);
        when(model.extract(any(),isNull(),anyList(),anyString())).thenReturn(criteria);
        var question=assistantRequest("messages",token,java.util.Map.of("message","八人会议"));
        var draft=json.readTree(http.send(question,HttpResponse.BodyHandlers.ofString()).body()).at("/data/draftId").asText();
        var request=assistantRequest("confirm",token,java.util.Map.of("draftId",draft,"room",2));
        var first=http.sendAsync(request,HttpResponse.BodyHandlers.ofString());
        var second=http.sendAsync(request,HttpResponse.BodyHandlers.ofString());
        var a=first.join();
        var b=second.join();
        assertThat(a.statusCode()).as(a.body()).isEqualTo(200);
        assertThat(b.statusCode()).as(b.body()).isEqualTo(200);
        var receipt=json.readTree(a.body()).path("data");
        assertThat(json.readTree(b.body()).path("data")).isEqualTo(receipt);
        assertThat(jdbc.queryForObject("SELECT booking_id FROM assistant_receipts WHERE draft_id=?",String.class,draft))
                .isEqualTo(receipt.path("bookingId").asText());
        assertThat(slots(receipt.path("bookingId").asText())).containsExactly(660,690);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bookings WHERE room=2 AND booked_day=? AND first_min=660",Integer.class,date)).isEqualTo(1);
    }

    private List<Integer> slots(String id) {
        return jdbc.queryForList("SELECT minute_of_day FROM slots WHERE booking=? ORDER BY minute_of_day", Integer.class, id);
    }

    private String registerAndLogin() throws Exception {
        String form = "username=it_" + UUID.randomUUID().toString().replace("-", "") + "&password=room-test-password";
        data("POST", "/api/register", null, form, 201);
        return data("POST", "/api/login", null, form, 200).get("token").asText();
    }

    private static String window(LocalDate date, String start, String end) {
        return "room=1&attendees=1&date=" + date + "&start=" + start + "&end=" + end;
    }

    private JsonNode data(String method, String path, String token, String form, int status) throws Exception {
        HttpResponse<String> response = send(method, path, token, form);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return json.readTree(response.body()).get("data");
    }

    private HttpResponse<String> send(String method, String path, String token, String form) throws Exception {
        return http.send(request(method, path, token, form), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String method, String path, String token, String form) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .timeout(Duration.ofSeconds(15));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (form == null) {
            return builder.method(method, HttpRequest.BodyPublishers.noBody()).build();
        }
        return builder.header("Content-Type", "application/x-www-form-urlencoded")
            .method(method, HttpRequest.BodyPublishers.ofString(form)).build();
    }
}
