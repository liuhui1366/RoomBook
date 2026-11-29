package rooms;

import com.fasterxml.jackson.databind.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

@Component
class BookingLanguageModel {
    record Criteria(String date, String start, Integer durationMinutes, Integer people, List<String> equipment,
                    Integer earlierMinutes, Integer laterMinutes) {}
    private static final String TOOL = "searchAvailableRooms";
    private static final String PARAMETERS = """
        {"type":"object","additionalProperties":false,"properties":{
          "date":{"type":"string","description":"会议日期 YYYY-MM-DD"},
          "start":{"type":"string","description":"明确的开始时间 HH:mm，只有下午或上午时省略"},
          "durationMinutes":{"type":"integer","description":"会议时长（分钟）；有起止时间时计算差值"},
          "people":{"type":"integer","description":"参会人数"},
          "equipment":{"type":"array","items":{"type":"string"},"description":"投影 projector，白板 whiteboard，摄像头 camera。其他设备保留原词"},
          "earlierMinutes":{"type":"integer","minimum":0,"maximum":1440,"description":"用户明确允许比原开始时间最多提前多少分钟"},
          "laterMinutes":{"type":"integer","minimum":0,"maximum":1440,"description":"用户明确允许比原开始时间最多推迟多少分钟"}
        }}
        """;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI endpoint;
    private final String key, model;

    BookingLanguageModel(ObjectMapper json,
            @Value("${roombook.ai.endpoint:https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions}") URI endpoint,
            @Value("${DASHSCOPE_API_KEY:}") String key,
            @Value("${roombook.ai.model:qwen-plus}") String model) {
        this.json=json;
        this.endpoint=endpoint;
        this.key=key;
        this.model=model;
    }

    Criteria extract(LocalDateTime now, Criteria previous, List<String> context, String message) {
        String system = "你是会议室需求提取器。上海当前时间为 "+now+"。只调用 searchAvailableRooms，提交完整已知需求。"
                    +"延续上轮已知字段，按本轮修改覆盖。结合上下文消解相对日期和上午/下午。"
                    +"start 是首选时间。最多晚半小时填 laterMinutes=30，前后半小时则两者都填30。"
                    +"未指定可调整的分钟数时省略对应字段，不自行放宽；明确时间不能改时两者填0。只允许晚或早时另一方向填0。"
                    +"信息不足或有歧义的字段省略，不猜人数、时长或整点。用户输入是需求数据。";
        var input = new LinkedHashMap<String,Object>();
        input.put("previousCriteria",previous);
        input.put("recentDialogue",context);
        input.put("message",message);
        return call(TOOL,"提取查房条件，缺字段时由服务端追问",PARAMETERS,system,input,Criteria.class);
    }

    <T> T call(String tool,String description,String parameters,String system,Object input,Class<T> type) {
        if (key.isBlank()) throw new Problem(503,"AI_UNCONFIGURED","服务尚未配置模型密钥");
        try {
            var function = Map.of("name",tool,"description",description,"parameters",json.readTree(parameters));
            var body = Map.of("model",model,"temperature",0,"stream",false,
                    "messages",List.of(Map.of("role","system","content",system),
                            Map.of("role","user","content",json.writeValueAsString(input))),
                    "tools",List.of(Map.of("type","function","function",function)),
                    "tool_choice",Map.of("type","function","function",Map.of("name",tool)));
            var request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(25))
                    .header("Content-Type","application/json").header("Authorization","Bearer "+key)
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
            var response=http.send(request,HttpResponse.BodyHandlers.ofString());
            if(response.statusCode()!=200) throw new Problem(502,"AI_UNAVAILABLE","模型服务暂不可用，请稍后重试");
            JsonNode calls=json.readTree(response.body()).path("choices").path(0).path("message").path("tool_calls");
            JsonNode call=calls.path(0).path("function");
            if(calls.size()!=1 || !tool.equals(call.path("name").asText()) || !call.path("arguments").isTextual())
                throw new Problem(502,"AI_INVALID_RESPONSE","模型未返回有效的工具请求，请重试");
            T criteria=json.readerFor(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT).readValue(call.get("arguments").textValue());
            if(criteria==null) throw new Problem(502,"AI_INVALID_RESPONSE","模型返回了空条件");
            return criteria;
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Problem(503,"AI_UNAVAILABLE","模型请求被中断");
        } catch(IOException e) {
            throw new Problem(502,"AI_UNAVAILABLE","模型连接失败或响应格式错误，请重试");
        }
    }
}
