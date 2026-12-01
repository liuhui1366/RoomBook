package rooms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.context.WebServerApplicationContext;
import static org.assertj.core.api.Assertions.assertThat;

/** Use the production HTTP routes in independent JVMs against one migrated MySQL database. */
@EnabledIfEnvironmentVariable(named="ROOMBOOK_MYSQL_TEST_URL", matches="jdbc:mysql:.+")
class CrossInstanceBookingTest {
    private final ObjectMapper json=new ObjectMapper();
    private final HttpClient http=HttpClient.newHttpClient();
    private final String mysql=System.getenv("ROOMBOOK_MYSQL_TEST_URL");
    @TempDir Path temp;

    // The child reports its OS-assigned port only after the application is ready.
    public static void main(String[] args) throws Exception {
        var context=(WebServerApplicationContext)SpringApplication.run(RoomBookApplication.class,args);
        Path ready=Path.of(System.getProperty("roombook.test.ready"));
        Path staged=ready.resolveSibling(ready.getFileName()+".tmp");
        Files.writeString(staged,Integer.toString(context.getWebServer().getPort()));
        Files.move(staged,ready);
    }

    private record Node(Process process,String base) implements AutoCloseable {
        public void close() {
            process.destroyForcibly();
            process.onExit().join();
        }
    }

    private Node launch(String name,int fixturePort) throws Exception {
        Path ready=temp.resolve(name+".port"), log=temp.resolve(name+".log");
        var builder=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-Xmx160m","-Droombook.test.ready="+ready,"-cp",
                System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),
                getClass().getName(),"--server.port=0","--server.address=127.0.0.1","--roombook.jobs.enabled=false",
                "--spring.datasource.url="+mysql,"--roombook.ai.endpoint=http://127.0.0.1:"+fixturePort+"/model",
                "--DASHSCOPE_API_KEY=local-fixture");
        Process child=builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(90);
            while(!Files.exists(ready) && child.isAlive() && System.nanoTime()<deadline) Thread.sleep(100);
            if(!Files.exists(ready))
                throw new AssertionError("Startup of "+name+" failed or timed out\n"+new String(Files.readAllBytes(log),StandardCharsets.UTF_8));
            return new Node(child,"http://127.0.0.1:"+Files.readString(ready)+"/api");
        } catch(Exception | AssertionError e) {
            child.destroyForcibly().onExit().join();
            throw e;
        }
    }

    private HttpRequest post(Node node,String path,String token,String body,String type) {
        var b=HttpRequest.newBuilder(URI.create(node.base()+path)).timeout(Duration.ofSeconds(20));
        if(token!=null) b.header("Authorization","Bearer "+token);
        return b.header("Content-Type",type).POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }
    private JsonNode data(HttpResponse<String> response,int expected) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(expected);
        return json.readTree(response.body()).path("data");
    }
    private JsonNode send(HttpRequest request,int status) throws Exception {
        return data(http.send(request,HttpResponse.BodyHandlers.ofString()),status);
    }
    private String login(Node n,String name) throws Exception {
        String form="username="+name+"&password=cross-instance-test";
        send(post(n,"/register",null,form,"application/x-www-form-urlencoded"),201);
        return send(post(n,"/login",null,form,"application/x-www-form-urlencoded"),200).path("token").asText();
    }
    private HttpRequest assistant(Node n,String path,String token,Map<String,?> body) throws Exception {
        return post(n,"/assistant/"+path,token,json.writeValueAsString(body),"application/json");
    }
    private JsonNode readDrafts(Node node,String token,String suffix,int expected) throws Exception {
        var request=HttpRequest.newBuilder(URI.create(node.base()+"/assistant/drafts"+suffix)).timeout(Duration.ofSeconds(20))
                .header("Authorization","Bearer "+token).GET().build();
        return send(request,expected);
    }
    private JsonNode draft(Node n,String token) throws Exception {
        return send(assistant(n,"messages",token,Map.of("message","一人开会半小时")),200);
    }
    private Map<String,Object> choice(JsonNode offer) {
        assertThat(offer.path("state").asText()).isEqualTo("CHOICES");
        return Map.of("draftId",offer.path("draftId").asText(),"room",offer.at("/rooms/0/id").intValue());
    }
    private void cancel(Node n,String token,JsonNode receipt) throws Exception {
        send(post(n,"/bookings/"+receipt.path("bookingId").asText()+"/cancel",token,"","application/x-www-form-urlencoded"),200);
    }

    @Test void shareAuthDraftsAndAtomicReceiptsAcrossRestarts() throws Exception {
        var fixture=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var criteria=Map.of("date",LocalDate.now(BookingStore.ZONE).plusDays(12).toString(),"start","14:00",
                "durationMinutes",30,"people",1,"equipment",List.of());
        var function=Map.of("name","searchAvailableRooms","arguments",json.writeValueAsString(criteria));
        byte[] modelReply=json.writeValueAsBytes(Map.of("choices",List.of(Map.of("message",
                Map.of("tool_calls",List.of(Map.of("function",function)))))));
        var lastModelInput=new AtomicReference<JsonNode>();
        fixture.createContext("/model",x->{
            try(x) {
                var request=json.readTree(x.getRequestBody());
                lastModelInput.set(json.readTree(request.at("/messages/1/content").asText()));
                x.sendResponseHeaders(200,modelReply.length);
                x.getResponseBody().write(modelReply);
            }
        });
        fixture.start();
        int port=fixture.getAddress().getPort();
        try(Node b=launch("B",port); Connection db=DriverManager.getConnection(mysql,
                System.getenv("ROOMBOOK_MYSQL_USER"),System.getenv("ROOMBOOK_MYSQL_PASSWORD"))) {
            String name="it_"+UUID.randomUUID().toString().replace("-","");
            String token;
            Map<String,Object> recovery,afterRestart;
            try(Node a=launch("A",port)) {
                token=login(a,name);
                var offer=draft(a,token);
                var original=choice(offer);
                String stranger=login(b,"it_"+UUID.randomUUID().toString().replace("-",""));
                assertThat(readDrafts(b,stranger,"",200).isEmpty()).isTrue();
                readDrafts(b,stranger,"/"+original.get("draftId"),404);
                assertThat(readDrafts(b,token,"/"+original.get("draftId"),200).path("offer")).isEqualTo(offer);
                send(assistant(b,"confirm",stranger,original),404);
                var revised=send(assistant(b,"messages",token,Map.of("draftId",original.get("draftId"),"message","还是半小时")),200);
                assertThat(lastModelInput.get().at("/previousCriteria/start").asText()).isEqualTo("14:00");
                assertThat(lastModelInput.get().at("/recentDialogue/0").asText()).contains("一人开会半小时");
                send(assistant(a,"confirm",token,original),404);
                var selection=choice(revised);
                var first=http.sendAsync(assistant(a,"confirm",token,selection),HttpResponse.BodyHandlers.ofString());
                var second=http.sendAsync(assistant(b,"confirm",token,selection),HttpResponse.BodyHandlers.ofString());
                var receipt=data(first.join(),200);
                assertThat(data(second.join(),200)).isEqualTo(receipt);
                assertThat(Database.rows(db,"SELECT id FROM bookings WHERE owner_name=?",name)).singleElement()
                        .satisfies(row->assertThat(row[0]).isEqualTo(receipt.path("bookingId").asText()));
                assertThat(Database.rows(db,"SELECT booking_id FROM assistant_receipts WHERE draft_id=?",selection.get("draftId")))
                        .singleElement().satisfies(row->assertThat(row[0]).isEqualTo(receipt.path("bookingId").asText()));
                assertThat(Database.rows(db,"SELECT booking FROM notices WHERE booking=? AND kind='BOOKED'",receipt.path("bookingId").asText())).hasSize(1);
                cancel(b,token,receipt);
                var expired=choice(draft(a,token));
                Database.update(db,"UPDATE assistant_drafts SET expires_at=0 WHERE draft_id=?",expired.get("draftId"));
                send(assistant(b,"confirm",token,expired),404);
                recovery=choice(draft(a,token));
                afterRestart=choice(draft(a,token));
            }
            // A has been killed. B accepts the existing token and unconfirmed draft.
            var saved=readDrafts(b,token,"",200).findValuesAsText("draftId");
            assertThat(saved).containsExactlyInAnyOrder(recovery.get("draftId").toString(),afterRestart.get("draftId").toString());
            var reopened=readDrafts(b,token,"/"+recovery.get("draftId"),200).path("offer");
            cancel(b,token,send(assistant(b,"confirm",token,choice(reopened)),200));
            try(Node restarted=launch("A-restarted",port)) {
                var surviving=readDrafts(restarted,token,"",200);
                assertThat(surviving.size()).isOne();
                var remaining=readDrafts(restarted,token,"/"+surviving.at("/0/draftId").asText(),200).path("offer");
                var receipt=send(assistant(restarted,"confirm",token,choice(remaining)),200);
                assertThat(send(assistant(b,"confirm",token,afterRestart),200)).isEqualTo(receipt);
                cancel(b,token,receipt);
                send(post(b,"/logout",token,"","application/x-www-form-urlencoded"),200);
                send(assistant(restarted,"confirm",token,afterRestart),401);
            }
        } finally { fixture.stop(0); }
    }
}
