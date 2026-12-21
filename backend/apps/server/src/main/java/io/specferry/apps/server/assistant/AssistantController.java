package io.specferry.apps.server.assistant;

import io.specferry.apps.server.assistant.ContractFiles.Source;
import io.specferry.apps.server.auth.ProjectAccessGuard;
import io.specferry.apps.server.service.ChangeValidationException;
import io.specferry.apps.server.service.ProjectQueryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.function.BiFunction;

@RestController
@RequestMapping("/api/v1/projects/{projectId}/lines/{lineId}/assistant")
public class AssistantController {
    public record Ask(@NotBlank @Size(max = 1500) String question, @NotNull @PositiveOrZero Long rev,
                      @Size(max = 64) String objectId, @Size(max = 3) List<@NotBlank @Size(max = 1500) String> previous,
                      @Pattern(regexp = "agent|search") String mode) {
        public Ask(String question, Long rev, String objectId, List<String> previous) {
            this(question, rev, objectId, previous, null);
        }
    }
    public record Context(long rev, String mode, List<String> examples) {}
    public record Answer(long rev, String mode, String answer, List<Source> sources, List<String> actions,
                         List<String> suggestions) {}

    private final ProjectQueryService projects;
    private final ObjectProvider<ProjectAccessGuard> guards;
    private final ScopeAgent agent;
    private final Semaphore slots = new Semaphore(4);

    AssistantController(ProjectQueryService projects, ObjectProvider<ProjectAccessGuard> guards, ScopeAgent agent) {
        this.projects = projects;
        this.guards = guards;
        this.agent = agent;
    }

    private <T> T withFiles(String projectId, String lineId, long rev, String objectId,
                            Authentication authentication, BiFunction<ContractFiles, Runnable, T> read) {
        if (authentication == null || guards.getIfAvailable() == null) throw new AccessDeniedException("未启用项目授权");
        String actor = authentication.getName();
        Runnable verify = () -> {
            var line = projects.listLines(projectId, actor).stream().filter(l -> l.lineId().equals(lineId))
                    .findFirst().orElseThrow(() -> new AccessDeniedException("分支不可用"));
            if (line.rev() != rev) throw new ChangeValidationException("rev", "分支已更新，请刷新后重新提问");
        };
        verify.run();
        if (!slots.tryAcquire()) throw new ChangeValidationException("question", "当前问答较多，请稍后重试");
        try {
            var snapshot = projects.snapshot(projectId, lineId, rev, actor);
            var files = new ContractFiles(snapshot.objects());
            if (objectId != null && files.get(objectId) == null) {
                throw new ChangeValidationException("objectId", "未找到当前版本的 HTTP 接口或模型");
            }
            T result = read.apply(files, verify);
            verify.run();
            return result;
        } finally {
            slots.release();
        }
    }

    @GetMapping("/context")
    public Context context(@PathVariable String projectId, @PathVariable String lineId, @RequestParam long rev,
                           @RequestParam(required = false) String objectId, Authentication authentication) {
        return withFiles(projectId, lineId, rev, objectId, authentication, (files, verify) ->
                new Context(rev, agent.enabled(projectId) ? "agent" : "search", files.examples(objectId)));
    }

    @PostMapping("/ask")
    public Answer ask(@PathVariable String projectId, @PathVariable String lineId,
                      @Valid @RequestBody Ask ask, Authentication authentication) {
        return withFiles(projectId, lineId, ask.rev(), ask.objectId(), authentication, (files, verify) -> {
            String question = ContractFiles.question(ask.question().strip());
            if ("search".equals(ask.mode()) || !agent.enabled(projectId)) {
                return matches(ask, files, List.of(), question, "文档检索仅匹配关键词，未调用模型。");
            }
            var tools = new ContractTools(files, verify);
            String focus = ask.objectId() == null ? "" : tools.read(ask.objectId(), 0);
            var history = ask.previous() == null ? List.of() :
                    ask.previous().stream().map(ContractFiles::question).toList();
            String answer;
            try {
                verify.run();
                answer = agent.reply(tools, "此前问题仅作指代参考：" + history + "\n当前问题：" + question
                        + "\n选中对象的读取结果：" + focus);
            } catch (AccessDeniedException | ChangeValidationException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                // 不把上游错误、凭据或请求原文返回给客户端。
                answer = "";
            }
            return answer != null && !answer.isBlank() && !tools.sources().isEmpty()
                    ? new Answer(ask.rev(), "agent", answer, tools.sources(), tools.actions(), List.of())
                    : matches(ask, files, tools.candidates(), question, "未获得可核实的模型回答，已切换为文档检索。");
        });
    }

    private Answer matches(Ask ask, ContractFiles files, List<Source> candidates, String query, String notice) {
        List<Source> matches = candidates.isEmpty() || ask.objectId() != null
                ? files.search(query, ask.objectId()) : candidates;
        String message = matches.isEmpty() ? "没有匹配项，请试试接口名、路径或字段名。"
                : "匹配 " + matches.size() + " 项" + (matches.size() > 12 ? "，显示前 12 项" : "") + "，可打开原文查看详情。";
        return new Answer(ask.rev(), "search", notice + "\n" + message, matches.stream().limit(12).toList(),
                List.of(), matches.isEmpty() ? files.suggestions(query, ask.objectId()) : List.of());
    }
}
