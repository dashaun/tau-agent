package dev.tau.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.tau.session.FileSessionRepository.SessionResolution;
import dev.tau.session.FileSessionRepository.SessionSummary;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventQuery;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.compaction.ChatModelSummarizer;
import org.springframework.ai.session.compaction.CompactionResult;
import org.springframework.ai.session.compaction.TurnCountTrigger;
import org.springframework.ai.session.compaction.WindowCompactionStrategy;
import tools.jackson.databind.json.JsonMapper;

class FileSessionRepositoryTests {

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    @TempDir
    Path tempDir;

    private FileSessionRepository repository;
    private SessionService sessionService;

    @BeforeEach
    void setUp() {
        this.repository = new FileSessionRepository(tempDir.resolve("sessions"), JSON_MAPPER);
        this.sessionService = DefaultSessionService.builder()
                .sessionRepository(repository)
                .build();
    }

    @Test
    void persistsOneFilePerSessionAndReloadsMessagesToolCallsAndMetadata() {
        Session s1 = sessionService.create(CreateSessionRequest.builder()
                .id("session-alpha")
                .metadata("workspace", "/work/a")
                .metadata("model", "claude-sonnet-4-6")
                .build());
        Session s2 = sessionService.create(CreateSessionRequest.builder()
                .id("session-beta")
                .metadata("workspace", "/work/b")
                .build());

        assertThat(Files.exists(repository.sessionFilePath("session-alpha"))).isTrue();
        assertThat(Files.exists(repository.sessionFilePath("session-beta"))).isTrue();

        sessionService.appendMessage(s1.id(), new UserMessage("Read pom.xml"));
        sessionService.appendMessage(
                s1.id(),
                AssistantMessage.builder()
                        .content("Inspecting pom.xml")
                        .toolCalls(List.of(new AssistantMessage.ToolCall(
                                "call_1", "function", "readFile", "{\"path\":\"pom.xml\"}")))
                        .build());
        sessionService.appendMessage(
                s1.id(),
                ToolResponseMessage.builder()
                        .responses(List.of(new ToolResponseMessage.ToolResponse(
                                "call_1", "readFile", "{\"content\":\"<project/>\"}")))
                        .build());
        sessionService.appendMessage(s1.id(), new AssistantMessage("Done reading pom.xml."));

        FileSessionRepository reloadedRepo = new FileSessionRepository(tempDir.resolve("sessions"), JSON_MAPPER);
        SessionService reloadedService = DefaultSessionService.builder()
                .sessionRepository(reloadedRepo)
                .build();

        Session loaded = reloadedService.findById("session-alpha");
        assertThat(loaded).isNotNull();
        assertThat(loaded.metadata())
                .containsEntry("workspace", "/work/a")
                .containsEntry("model", "claude-sonnet-4-6");

        List<Message> messages = reloadedService.getActiveMessages("session-alpha");
        assertThat(messages).hasSize(4);
        assertThat(messages.get(0)).isInstanceOf(UserMessage.class);
        assertThat(messages.get(0).getText()).isEqualTo("Read pom.xml");

        AssistantMessage reloadedToolCall = (AssistantMessage) messages.get(1);
        assertThat(reloadedToolCall.hasToolCalls()).isTrue();
        assertThat(reloadedToolCall.getToolCalls().getFirst().name()).isEqualTo("readFile");
        assertThat(reloadedToolCall.getToolCalls().getFirst().arguments()).isEqualTo("{\"path\":\"pom.xml\"}");

        ToolResponseMessage reloadedToolResponse = (ToolResponseMessage) messages.get(2);
        assertThat(reloadedToolResponse.getResponses().getFirst().responseData()).contains("<project/>");
        assertThat(messages.get(3).getText()).isEqualTo("Done reading pom.xml.");

        assertThat(reloadedRepo.findByMetadata("workspace", "/work/b"))
                .extracting(Session::id)
                .containsExactly(s2.id());
        assertThat(reloadedService.searchEvents("session-alpha", EventQuery.keyword("pom.xml"))).isNotEmpty();
    }

    @Test
    void enforcesOptimisticLockingDuplicateEventIdsAndExpiration() {
        Instant now = Instant.now();
        Session active = Session.builder()
                .id("active-1")
                .createdAt(now)
                .expiresAt(now.plusSeconds(3600))
                .build();
        Session expired = Session.builder()
                .id("expired-1")
                .createdAt(now.minusSeconds(7200))
                .expiresAt(now.minusSeconds(60))
                .build();

        assertThat(repository.saveIfAbsent(active)).isTrue();
        assertThat(repository.saveIfAbsent(active)).isFalse();
        repository.save(expired);
        assertThat(repository.getEventVersion("active-1")).isZero();

        SessionEvent e1 = SessionEvent.builder()
                .id("evt-1")
                .sessionId("active-1")
                .type(EventType.MESSAGE)
                .message(new UserMessage("hello"))
                .build();
        repository.appendEvent(e1);
        assertThat(repository.getEventVersion("active-1")).isEqualTo(1L);

        assertThatThrownBy(() -> repository.appendEvent(e1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Duplicate event id");

        SessionEvent e2 = SessionEvent.builder()
                .id("evt-2")
                .sessionId("active-1")
                .type(EventType.MESSAGE)
                .message(new AssistantMessage("hi"))
                .build();

        assertThat(repository.appendEvents("active-1", List.of(e2), 0L)).isFalse();
        assertThat(repository.findEvents("active-1", EventFilter.all())).hasSize(1);

        assertThat(repository.appendEvents("active-1", List.of(e2), 1L)).isTrue();
        assertThat(repository.getEventVersion("active-1")).isEqualTo(2L);
        assertThat(repository.findEvents("active-1", EventFilter.all())).hasSize(2);

        assertThat(repository.deleteExpiredSessions(now)).isEqualTo(1);
        assertThat(repository.findById("expired-1")).isNull();
        assertThat(repository.findById("active-1")).isNotNull();
    }

    @Test
    void rejectsPathTraversalSessionIds() {
        assertThat(FileSessionRepository.isValidSessionId("../escape")).isFalse();
        assertThat(FileSessionRepository.isValidSessionId("a/b")).isFalse();
        assertThat(FileSessionRepository.isValidSessionId("valid_session-1.0")).isTrue();

        Session bad = Session.builder().id("../escape").build();
        assertThatThrownBy(() -> repository.save(bad)).isInstanceOf(IllegalArgumentException.class);
        assertThat(repository.findById("../escape")).isNull();
    }

    @Test
    void roundTripsCompactionBoundariesAndRecursiveSummariesAcrossReload() {
        sessionService.create(CreateSessionRequest.builder().id("compact-session").build());
        for (int i = 1; i <= 4; i++) {
            sessionService.appendMessage("compact-session", new UserMessage("Question " + i));
            sessionService.appendMessage("compact-session", new AssistantMessage("Answer " + i));
        }

        ChatModel stubSummarizerModel = prompt -> new ChatResponse(
                List.of(new Generation(new AssistantMessage("Summary of earlier questions 1 and 2."))));

        WindowCompactionStrategy strategy = WindowCompactionStrategy.builder()
                .lastTurns(2)
                .summarizer(ChatModelSummarizer.builder(stubSummarizerModel).build())
                .build();

        CompactionResult result = sessionService.compact("compact-session", new TurnCountTrigger(3), strategy);
        assertThat(result.isUnchanged()).isFalse();
        assertThat(result.coveredEventCount()).isEqualTo(4);

        FileSessionRepository reloadedRepo = new FileSessionRepository(tempDir.resolve("sessions"), JSON_MAPPER);
        SessionService reloadedService = DefaultSessionService.builder()
                .sessionRepository(reloadedRepo)
                .build();

        assertThat(reloadedService.getActiveMessages("compact-session"))
                .extracting(Message::getText)
                .contains("Summary of earlier questions 1 and 2.", "Question 3", "Answer 3", "Question 4", "Answer 4")
                .doesNotContain("Question 1", "Question 2");

        List<SessionEvent> allEvents = reloadedService.getEvents("compact-session", EventFilter.all());
        assertThat(allEvents).anyMatch(e -> EventType.COMPACTION.equals(e.getType()));
        assertThat(allEvents).anyMatch(e -> e.hasMessage() && "Question 1".equals(e.getMessage().getText()));

        List<SessionSummary> summaries = reloadedRepo.listSessions();
        assertThat(summaries).hasSize(1);
        assertThat(summaries.getFirst().compacted()).isTrue();
    }

    @Test
    void resolvesSessionsByExactIdOrUniquePrefix() {
        sessionService.create(CreateSessionRequest.builder().id("abc11111-session").build());
        sessionService.create(CreateSessionRequest.builder().id("abc22222-session").build());
        sessionService.create(CreateSessionRequest.builder().id("xyz99999-session").build());

        assertThat(repository.resolveByIdOrPrefix("abc11111-session"))
                .isInstanceOfSatisfying(SessionResolution.Found.class,
                        found -> assertThat(found.session().id()).isEqualTo("abc11111-session"));
        assertThat(repository.resolveByIdOrPrefix("xyz"))
                .isInstanceOfSatisfying(SessionResolution.Found.class,
                        found -> assertThat(found.session().id()).isEqualTo("xyz99999-session"));
        assertThat(repository.resolveByIdOrPrefix("abc"))
                .isInstanceOfSatisfying(SessionResolution.Ambiguous.class,
                        amb -> assertThat(amb.matches()).hasSize(2));
        assertThat(repository.resolveByIdOrPrefix("missing"))
                .isInstanceOf(SessionResolution.NotFound.class);
    }

    @Test
    void savePreservesExistingEventsWhenUpdatingSessionMetadata() {
        Session initial = Session.builder()
                .id("meta-update")
                .metadata(Map.of("workspace", "/a"))
                .build();
        repository.save(initial);
        sessionService.appendMessage("meta-update", new UserMessage("persisted message"));

        Session updated = Session.builder()
                .id("meta-update")
                .createdAt(initial.createdAt())
                .metadata(Map.of("workspace", "/a", "model", "gpt-4.1"))
                .build();
        repository.save(updated);

        assertThat(repository.findById("meta-update").metadata()).containsEntry("model", "gpt-4.1");
        assertThat(sessionService.getActiveMessages("meta-update")).hasSize(1);
    }
}
