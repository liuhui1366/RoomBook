package rooms;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named="ROOMBOOK_AI_LIVE_EVAL", matches="1")
class BookingLanguageEvalTest {
    private BookingLanguageModel configuredModel() {
        return new BookingLanguageModel(new ObjectMapper(),
                URI.create(System.getenv().getOrDefault("ROOMBOOK_AI_ENDPOINT","https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions")),
                System.getenv().getOrDefault("DASHSCOPE_API_KEY",""),System.getenv().getOrDefault("ROOMBOOK_AI_MODEL","qwen-plus"));
    }

    @Test void chineseReportQuestionsAgainstConfiguredModel() {
        var model=configuredModel();
        var today=java.time.LocalDate.parse("2026-11-25");
        var first=ReportAssistant.extract(model,today,null,"上周哪间会议室使用率最高？");
        assertThat(first.operation()).isEqualTo("rank");
        assertThat(first.from()).isEqualTo("2026-11-16");
        assertThat(first.to()).isEqualTo("2026-11-22");
        assertThat(first.limit()).isEqualTo(1);
        var comparison=ReportAssistant.extract(model,today,first,"它比上上周高了多少？");
        assertThat(comparison.operation()).isEqualTo("compare");
        assertThat(comparison.room()).isEqualTo("previous");
        assertThat(comparison.from()).isEqualTo(first.from());
        assertThat(comparison.to()).isEqualTo(first.to());
        assertThat(comparison.baseFrom()).isEqualTo("2026-11-09");
        assertThat(comparison.baseTo()).isEqualTo("2026-11-15");
        var peak=ReportAssistant.extract(model,today,null,"上个月所有房间合计哪个半小时最忙？");
        assertThat(peak.operation()).isEqualTo("peak");
        assertThat(peak.groupBy()).isEqualTo("halfHour");
        assertThat(peak.from()).isEqualTo("2026-10-01");
        assertThat(peak.to()).isEqualTo("2026-10-31");
    }

    @Test void chineseRequestsAgainstConfiguredModel() {
        var model=configuredModel();
        var now=LocalDateTime.parse("2030-06-03T10:00");
        String message="明天下午帮我找个能坐六个人、有投影的会议室，开一小时";
        var first=model.extract(now,null,List.of(),message);
        assertThat(first.date()).isEqualTo("2030-06-04");
        assertThat(first.start()).as("下午尚未指定几点").isNull();
        assertThat(first.durationMinutes()).isEqualTo(60);
        assertThat(first.people()).isEqualTo(6);
        assertThat(first.equipment()).containsExactly("projector");
        var second=model.extract(now,first,List.of(message,"请补充几点开始。"),"两点");
        assertThat(second).isEqualTo(new BookingLanguageModel.Criteria("2030-06-04","14:00",60,6,List.of("projector"),null,null));
        var revised=model.extract(now,second,List.of(),"改成八个人，其他不变");
        assertThat(revised).isEqualTo(new BookingLanguageModel.Criteria("2030-06-04","14:00",60,8,List.of("projector"),null,null));
        var flexible=model.extract(now,revised,List.of(),"最多晚半小时，不能提前。");
        assertThat(flexible.start()).isEqualTo("14:00");
        assertThat(flexible.laterMinutes()).isEqualTo(30);
        assertThat(flexible.earlierMinutes()).isIn(null,0);
        assertThat(flexible.equipment()).containsExactly("projector");
    }
}
