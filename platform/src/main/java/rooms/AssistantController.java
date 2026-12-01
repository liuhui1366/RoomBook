package rooms;

import java.sql.SQLException;
import java.util.UUID;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
class AssistantController {
    record Message(String draftId,String message) {}
    record Confirmation(String draftId,int room,String start) {}
    record ReportMessage(String conversationId,String message) {}
    record Envelope(String code,String message,String traceId,Object data) {}

    private final BookingAssistant assistant;
    private final Accounts accounts;
    private final ReportAssistant reports;
    AssistantController(BookingAssistant assistant,Accounts accounts,ReportAssistant reports) {
        this.assistant=assistant;
        this.accounts=accounts;
        this.reports=reports;
    }
    @GetMapping(value={"/assistant","/assistant/reports"},produces="text/html;charset=UTF-8")
    ClassPathResource page() { return new ClassPathResource("assistant.html"); }

    @PostMapping("/api/admin/assistant/reports")
    ResponseEntity<Envelope> report(@RequestHeader(value="Authorization",required=false) String header,
                                    @RequestBody ReportMessage request) throws SQLException {
        var result=reports.chat(user(header),request.conversationId(),request.message());
        return reply(200,"OK",result.answer().message(),result);
    }

    private Accounts.User user(String header) throws SQLException {
        return accounts.authenticate(header!=null && header.startsWith("Bearer ")?header.substring(7):"");
    }
    private ResponseEntity<Envelope> reply(int status,String code,String message,Object data) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .body(new Envelope(code,message,UUID.randomUUID().toString(),data));
    }
    @GetMapping("/api/assistant/drafts")
    ResponseEntity<Envelope> recentDrafts(@RequestHeader(value="Authorization",required=false) String header) throws SQLException {
        return reply(200,"OK","已读取最近草稿",assistant.recent(user(header)));
    }
    @GetMapping("/api/assistant/drafts/{id}")
    ResponseEntity<Envelope> getDraft(@RequestHeader(value="Authorization",required=false) String header,
                                      @PathVariable String id) throws SQLException {
        return reply(200,"OK","已读取预约草稿",assistant.load(user(header),id));
    }
    @PostMapping("/api/assistant/messages")
    ResponseEntity<Envelope> chat(@RequestHeader(value="Authorization",required=false) String header,
                                   @RequestBody Message request) throws SQLException {
        var result=assistant.chat(user(header),request.draftId(),request.message());
        return reply(200,"OK",result.message(),result);
    }
    @PostMapping("/api/assistant/confirm")
    ResponseEntity<Envelope> confirm(@RequestHeader(value="Authorization",required=false) String header,
                                      @RequestBody Confirmation request) throws SQLException {
        var result=assistant.confirm(user(header),request.draftId(),request.room(),request.start());
        boolean booked=result.bookingId()!=null;
        return reply(booked?200:409,booked?"OK":"ROOM_UNAVAILABLE",result.message(),result);
    }
    @ExceptionHandler(Problem.class)
    ResponseEntity<Envelope> failure(Problem e) { return reply(e.status,e.code,e.getMessage(),null); }
    @ExceptionHandler(SQLException.class)
    ResponseEntity<Envelope> storageError() { return reply(503,"DATABASE_UNAVAILABLE","数据库暂不可用，请重试",null); }
}
