package rooms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Base64;
import java.util.UUID;
import static org.junit.Assert.*;

public class HttpSuite {
    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;
    private final Acceptance.Time clock = new Acceptance.Time();
    private BookingStore db;
    private Accounts accounts;
    private String alice, bob, day;

    @Before public void start() throws Exception {
        db = new BookingStore("jdbc:derby:memory:http"+UUID.randomUUID()+";create=true",clock);
        accounts = new Accounts(db,clock);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/",exchange -> Server.handle(db,accounts,exchange));
        server.start();
        day = LocalDate.now(clock).plusDays(1).toString();
        alice = signUp("alice");
        bob = signUp("bobby");
    }

    @After public void stop() { if (server != null) server.stop(0); }

    private JsonNode request(String method,String path,String token,String form,int expected,String code) throws Exception {
        return response(method,path,token,form,expected,code).get("data");
    }

    private JsonNode response(String method,String path,String token,String form,int expected,String code) throws Exception {
        URL url = new URL("http://127.0.0.1:"+server.getAddress().getPort()+"/api"+path);
        HttpURLConnection connection = (HttpURLConnection)url.openConnection(Proxy.NO_PROXY);
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(10000);
            if (token != null) connection.setRequestProperty("Authorization","Bearer "+token);
            if (form != null) {
                connection.setRequestProperty("Content-Type","application/x-www-form-urlencoded");
                connection.setDoOutput(true);
                try (OutputStream out = connection.getOutputStream()) { out.write(form.getBytes(StandardCharsets.UTF_8)); }
            }
            int status = connection.getResponseCode();
            try (InputStream in = status>=400 ? connection.getErrorStream() : connection.getInputStream()) {
                JsonNode response = JSON.readTree(in);
                assertEquals(response.toString(),expected,status);
                assertEquals(code,response.path("code").asText());
                assertFalse(response.path("traceId").asText().isEmpty());
                assertTrue(response.has("message") && response.has("data"));
                return response;
            }
        } finally { connection.disconnect(); }
    }

    private String signUp(String username) throws Exception {
        request("POST","/register",null,"username="+username+"&password=http-test-password",201,"OK");
        return loginEmployee(username);
    }

    private String loginEmployee(String username) throws Exception {
        return request("POST","/login",null,"username="+username+"&password=http-test-password",200,"OK").get("token").asText();
    }

    private String booking(int room) {
        return "date="+day+"&room="+room+"&start=10:00&end=11:00&attendees=2";
    }

    @Test public void deliveryRecoversExpiredClaimsAndPreservesInbox() throws Exception {
        String id=request("POST","/bookings",alice,booking(1),201,"OK").get("id").asText();
        db.transaction(c->Database.update(c,"UPDATE notices SET state='SENDING',claim_token='old',delivery_due=? WHERE booking=?",
                java.sql.Timestamp.valueOf("2000-01-01 00:00:00"),id));
        new Delivery(db).run();
        assertArrayEquals(new String[]{"INBOX_ONLY","1",null,null},db.query(
                "SELECT state,attempts,claim_token,delivery_due FROM notices WHERE booking=?",id).get(0));
    }

    private String loginAdmin() throws Exception {
        accounts.bootstrap("http-admin-password");
        return request("POST","/login",null,"username=admin&password=http-admin-password",200,"OK").get("token").asText();
    }

    @Test public void loginTokenIsStoredAsADigestAndExpiresAtEightHours() throws Exception {
        String digest = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(alice.getBytes(StandardCharsets.UTF_8)));
        assertEquals(digest,db.query("SELECT token_hash FROM login_sessions WHERE owner_name='alice'").get(0)[0]);
        clock.now = clock.now.plus(Duration.ofHours(8)).minusMillis(1);
        request("GET","/rooms",alice,null,200,"OK");
        String renewed = loginEmployee("alice");
        clock.now = clock.now.plusMillis(1);
        request("GET","/rooms",alice,null,401,"UNAUTHORIZED");
        request("GET","/rooms",renewed,null,200,"OK");
    }

    @Test public void decisionDistinguishesRejectionFromTimeout() throws Exception {
        String admin = loginAdmin();
        request("POST","/admin/rooms",admin,"id=1&name=Cedar&capacity=4&approval=true&reason=policy",200,"OK");
        String id = request("POST","/bookings",alice,booking(1),201,"OK").get("id").asText();
        String deny = "id="+id+"&approve=false";
        JsonNode error = response("POST","/admin/decision",admin,deny,400,"INVALID_REQUEST");
        assertEquals("Missing field: reason", error.get("message").asText());
        request("POST","/admin/decision",admin,deny+"&reason=unavailable",200,"OK");
        assertEquals("REJECTED",request("GET","/my-bookings?date="+day,alice,null,200,"OK").get(0).get("status").asText());
        request("POST","/bookings",bob,booking(1),201,"OK");
        clock.now = LocalDate.parse(day).atTime(10,0).atZone(clock.getZone()).toInstant();
        db.tick();
        bob = loginEmployee("bobby");
        assertEquals("EXPIRED",request("GET","/my-bookings?date="+day,bob,null,200,"OK").get(0).get("status").asText());
        assertTrue(db.query("SELECT booking FROM slots WHERE room=1").isEmpty());
    }

    @Test public void approvalRoomsRequireAdvanceSubmissionAndPreserveFailedMove() throws Exception {
        String admin = loginAdmin();
        request("POST","/admin/rooms",admin,"id=1&name=Cedar&capacity=4&approval=true&reason=policy",200,"OK");
        day = LocalDate.now(clock).toString();
        String id = request("POST","/bookings",alice,booking(2),201,"OK").get("id").asText();
        request("POST","/bookings",alice,booking(1),409,"APPROVAL_CLOSED");
        clock.now = clock.now.plusSeconds(120);
        request("POST","/bookings",bob,booking(3),201,"OK");
        request("PUT","/bookings/"+id,alice,booking(1),409,"APPROVAL_CLOSED");
        JsonNode original = request("GET","/my-bookings?date="+day,alice,null,200,"OK").get(0);
        assertEquals(id,original.get("id").asText());
        assertEquals(2,original.get("room").intValue());
        assertEquals("CONFIRMED",original.get("status").asText());
        assertEquals(2,db.query("SELECT minute_of_day FROM slots WHERE room=2 AND booking=?",id).size());
        assertTrue(db.query("SELECT id FROM bookings WHERE room=1").isEmpty());
    }

    @Test public void calendarHoursMustBeExplicitEvenForAllDayClosure() throws Exception {
        String admin=loginAdmin();
        for(String rule : new String[]{"weekly&weekday="+LocalDate.parse(day).getDayOfWeek().getValue(),"override&date="+day}) {
            String form="room=1&reason=closed&kind="+rule;
            for(String fields : new String[]{"","&start=00:00","&end=00:00"}) {
                JsonNode error=response("POST","/admin/calendar",admin,form+fields,400,"INVALID_REQUEST");
                assertEquals("Missing field: "+(fields.contains("start")?"end":"start"),error.get("message").asText());
            }
            request("POST","/admin/calendar",admin,form+"&start=00:00&end=00:00",200,"OK");
            request("POST","/bookings",alice,booking(1),409,"ROOM_CLOSED");
        }
        assertEquals(2,db.query("SELECT seq FROM admin_log WHERE operation LIKE 'calendar-%'").size());
    }

    @Test public void approvalClosesAtStartEvenWhenTheScannerHasNotRun() throws Exception {
        String admin = loginAdmin();
        request("POST","/admin/rooms",admin,"id=1&name=Cedar&capacity=4&approval=true&reason=policy",200,"OK");
        String onTime = request("POST","/bookings",alice,booking(1),201,"OK").get("id").asText();
        String late = request("POST","/bookings",bob,"date="+day+"&room=1&start=11:00&end=12:00&attendees=2",201,"OK").get("id").asText();
        LocalDate meetingDay = LocalDate.parse(day);
        clock.now = meetingDay.atTime(9,59).atZone(clock.getZone()).toInstant();
        admin = loginAdmin();
        request("POST","/admin/decision",admin,"id="+onTime+"&approve=true&reason=reviewed",200,"OK");
        clock.now = meetingDay.atTime(10,0).atZone(clock.getZone()).toInstant();
        db.checkin(new Accounts.User("alice",false),onTime);
        for (int minute : new int[]{0,16}) {
            clock.now = meetingDay.atTime(11,minute).atZone(clock.getZone()).toInstant();
            request("POST","/admin/decision",admin,"id="+late+"&approve=true&reason=reviewed",409,"APPROVAL_CLOSED");
        }
        assertEquals("PENDING_APPROVAL",db.query("SELECT status FROM bookings WHERE id=?",late).get(0)[0]);
        db.tick();
        assertEquals("EXPIRED",db.query("SELECT status FROM bookings WHERE id=?",late).get(0)[0]);
        assertEquals("0",db.query("SELECT strikes FROM accounts WHERE username='bobby'").get(0)[0]);
        assertTrue(db.query("SELECT id FROM notices WHERE booking=? AND kind IN ('DECISION','NO_SHOW')",late).isEmpty());
        assertTrue(db.query("SELECT booking FROM slots WHERE booking=?",late).isEmpty());
    }

    @Test public void calendarConflictsRespectOverridesAndPreserveExistingBookings() throws Exception {
        String admin = loginAdmin();
        String cedar = request("POST","/bookings",alice,booking(1),201,"OK").get("id").asText();
        String maple = request("POST","/bookings",bob,booking(2),201,"OK").get("id").asText();
        int weekday = LocalDate.parse(day).getDayOfWeek().getValue();
        String weekly = "kind=weekly&room=1&weekday="+weekday+"&start=11:00&end=18:00&reason=hours";
        JsonNode conflict = request("POST","/admin/calendar",admin,weekly,409,"CONFLICT").path("conflicts").get(0);
        assertEquals(cedar,conflict.path("id").asText());
        assertEquals(600,conflict.path("startMinute").intValue());
        assertTrue(db.query("SELECT room FROM room_hours WHERE room=1").isEmpty());

        String override = "kind=override&room=1&date="+day+"&reason=hours&end=18:00&start=";
        request("POST","/admin/calendar",admin,override+"09:00",200,"OK");
        request("POST","/admin/calendar",admin,weekly,200,"OK");
        String holiday = "kind=holiday&date="+day+"&reason=closed";
        JsonNode conflicts = request("POST","/admin/calendar",admin,holiday,409,"CONFLICT").path("conflicts");
        assertEquals(1,conflicts.size());
        assertEquals(maple,conflicts.get(0).path("id").asText());
        assertTrue(db.query("SELECT booked_day FROM holidays").isEmpty());

        request("POST","/bookings/"+maple+"/cancel",bob,"",200,"OK");
        request("POST","/admin/calendar",admin,holiday,200,"OK");
        conflicts = request("POST","/admin/calendar",admin,override+"11:00",409,"CONFLICT").path("conflicts");
        assertEquals(1,conflicts.size());
        assertEquals(cedar,conflicts.get(0).path("id").asText());
        assertEquals("540",db.query("SELECT opens FROM day_override WHERE room=1").get(0)[0]);
        assertEquals(3,db.query("SELECT seq FROM admin_log WHERE operation LIKE 'calendar-%'").size());
    }

    @Test public void missedCheckinsNotifyOwnerOnceAndGiveExactSuspensionEnd() throws Exception {
        for (int i=0; i<3; i++) {
            String id = request("POST","/bookings",alice,booking(1),201,"OK").get("id").asText();
            clock.now = LocalDate.parse(day).atTime(10,15).atZone(clock.getZone()).toInstant();
            db.tick();
            db.tick();
            alice = loginEmployee("alice");
            int matches = 0;
            for (JsonNode notice : request("GET","/notifications",alice,null,200,"OK")) {
                if (!"NO_SHOW".equals(notice.path("kind").asText()) || !id.equals(notice.path("booking").asText())) continue;
                matches++;
                String message = notice.get("message").asText();
                assertTrue(message.contains(day+"T10:00"));
                assertEquals(i==2,message.contains("suspended until"));
                if (i==2) assertTrue(message.contains(clock.now.plus(java.time.Duration.ofDays(7)).atZone(clock.getZone()).toString()));
            }
            assertEquals(1,matches);
            day = LocalDate.parse(day).plusDays(1).toString();
        }
        assertEquals(0,request("GET","/notifications",loginEmployee("bobby"),null,200,"OK").size());
        request("POST","/bookings",alice,booking(1),403,"BOOKING_SUSPENDED");
        clock.now = clock.now.plus(java.time.Duration.ofDays(7));
        day = LocalDate.now(clock).plusDays(1).toString();
        alice = loginEmployee("alice");
        request("POST","/bookings",alice,booking(1),201,"OK");
    }

    @Test public void roleAndPrivacyContract() throws Exception {
        request("GET","/rooms",null,null,401,"UNAUTHORIZED");
        JsonNode room = request("GET","/rooms",bob,null,200,"OK").get(0);
        assertTrue(room.get("id").isIntegralNumber() && room.get("capacity").isIntegralNumber() && room.get("enabled").isBoolean());
        String id = request("POST","/bookings",alice,booking(1),201,"OK").get("id").asText();
        JsonNode busy = request("GET","/bookings?date="+day,bob,null,200,"OK").get(0);
        assertTrue(busy.get("busy").booleanValue());
        assertFalse(busy.has("id") || busy.has("holder"));
        request("GET","/bookings?scope=all&date="+day,bob,null,403,"FORBIDDEN");
        request("POST","/bookings/"+id+"/cancel",bob,"",403,"FORBIDDEN");
        request("POST","/admin/room-status",bob,"room=1&enabled=false&reason=testing",403,"FORBIDDEN");
        request("GET","/my-bookings?date=invalid",bob,null,400,"INVALID_DATE_FORMAT");
    }

    @Test public void usageReportRequiresAdminAndShowsBookedMinutes() throws Exception {
        String path = "/admin/reports/usage?from="+day+"&to="+day;
        request("POST","/bookings",alice,booking(1),201,"OK");
        request("GET",path,null,null,401,"UNAUTHORIZED");
        request("GET",path,bob,null,403,"FORBIDDEN");
        String admin = loginAdmin();
        JsonNode report = request("GET",path,admin,null,200,"OK");
        assertEquals(1, report.size());
        JsonNode room = report.get(0).path("rooms").get(0);
        assertEquals(1, room.get("room").intValue());
        assertEquals(60, room.get("bookedMinutes").intValue());
        assertEquals(540, room.get("availableMinutes").intValue());
        assertEquals("alice", report.get(0).path("users").get(0).get("username").asText());
    }

    @Test public void conflictingMovePreservesOriginalReservation() throws Exception {
        String id = request("POST","/bookings",alice,booking(1),201,"OK").get("id").asText();
        request("POST","/bookings",bob,booking(2),201,"OK");
        JsonNode conflict = request("POST","/bookings",bob,booking(1),409,"SLOT_CONFLICT");
        assertTrue(conflict.path("suggestions").path("rooms").size()>0);
        assertTrue(conflict.path("suggestions").path("slots").size()>0);
        request("PUT","/bookings/"+id,alice,booking(2),409,"SLOT_CONFLICT");
        JsonNode original = request("GET","/my-bookings?date="+day,alice,null,200,"OK").get(0);
        assertEquals(id,original.get("id").asText());
        assertEquals(1,original.get("room").intValue());
        request("POST","/bookings",bob,booking(1),409,"SLOT_CONFLICT");
        request("POST","/bookings/"+id+"/cancel",alice,"",200,"OK");
        request("POST","/bookings",bob,booking(1),201,"OK");
    }
}
