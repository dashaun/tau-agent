package dev.tau.session;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.util.Assert;
import tools.jackson.databind.json.JsonMapper;

/**
 * File-based {@link SessionRepository} storing one JSON file per Spring AI session
 * (e.g., {@code ~/.tau/sessions/<sessionId>.json}).
 *
 * <p>Uses Spring AI's {@link SessionEventCodec} for lossless message and compaction event
 * serialization, per-session locking for optimistic-concurrency {@link #appendEvents}, and
 * atomic temporary-file rewrites so session files remain intact on crashes or interrupts.
 */
public final class FileSessionRepository implements SessionRepository {

    public static final int SCHEMA_VERSION = 1;

    private static final Logger logger = LoggerFactory.getLogger(FileSessionRepository.class);
    private static final String FILE_EXTENSION = ".json";
    private static final Pattern SAFE_SESSION_ID = Pattern.compile("^[A-Za-z0-9._-]+$");

    private final Path sessionsDir;
    private final JsonMapper jsonMapper;
    private final SessionEventCodec codec;
    private final Map<String, Object> sessionLocks = new ConcurrentHashMap<>();

    public FileSessionRepository(Path sessionsDir, JsonMapper jsonMapper) {
        Assert.notNull(sessionsDir, "sessionsDir must not be null");
        Assert.notNull(jsonMapper, "jsonMapper must not be null");
        this.sessionsDir = sessionsDir.toAbsolutePath().normalize();
        this.jsonMapper = jsonMapper;
        this.codec = new SessionEventCodec(jsonMapper);
    }

    /**
     * Persisted JSON envelope for one session file.
     */
    public record StoredSessionFile(
            int schemaVersion,
            String id,
            Instant createdAt,
            Instant expiresAt,
            long version,
            Map<String, Object> metadata,
            List<StoredEvent> events) {

        public StoredSessionFile {
            metadata = metadata == null ? Map.of() : new LinkedHashMap<>(metadata);
            events = events == null ? List.of() : List.copyOf(events);
        }
    }

    /**
     * Persisted JSON representation of a single {@link SessionEvent}.
     */
    public record StoredEvent(
            String id,
            String sessionId,
            Instant timestamp,
            String type,
            String messageType,
            String text,
            String payload,
            Map<String, Object> metadata) {

        public StoredEvent {
            metadata = metadata == null ? Map.of() : new LinkedHashMap<>(metadata);
        }
    }

    /**
     * Summary metadata for listing persisted sessions in the CLI.
     */
    public record SessionSummary(
            Session session,
            int totalEvents,
            int activeEvents,
            int turnCount,
            Instant lastActivityAt,
            boolean compacted) {}

    /**
     * Result of resolving a session by exact ID or unique prefix.
     */
    public sealed interface SessionResolution {
        record Found(Session session) implements SessionResolution {}

        record NotFound(String query) implements SessionResolution {}

        record Ambiguous(String query, List<Session> matches) implements SessionResolution {}
    }

    public Path sessionsDirectory() {
        return this.sessionsDir;
    }

    public Path sessionFilePath(String sessionId) {
        return resolveSessionFile(sessionId);
    }

    public static boolean isValidSessionId(String sessionId) {
        return sessionId != null
                && !sessionId.isBlank()
                && !sessionId.contains("..")
                && SAFE_SESSION_ID.matcher(sessionId).matches();
    }

    @Override
    public Session save(Session session) {
        Assert.notNull(session, "session must not be null");
        String sessionId = session.id();
        Path file = resolveSessionFile(sessionId);
        synchronized (lockFor(sessionId)) {
            StoredSessionFile existing = readStoredFile(file);
            long version = existing != null ? existing.version() : 0L;
            List<StoredEvent> events = existing != null ? existing.events() : List.of();
            StoredSessionFile updated = new StoredSessionFile(
                    SCHEMA_VERSION,
                    session.id(),
                    session.createdAt(),
                    session.expiresAt(),
                    version,
                    session.metadata(),
                    events);
            writeStoredFileAtomic(file, updated);
            return session;
        }
    }

    @Override
    public boolean saveIfAbsent(Session session) {
        Assert.notNull(session, "session must not be null");
        String sessionId = session.id();
        Path file = resolveSessionFile(sessionId);
        synchronized (lockFor(sessionId)) {
            if (Files.exists(file)) {
                return false;
            }
            StoredSessionFile fresh = new StoredSessionFile(
                    SCHEMA_VERSION,
                    session.id(),
                    session.createdAt(),
                    session.expiresAt(),
                    0L,
                    session.metadata(),
                    List.of());
            writeStoredFileAtomic(file, fresh);
            return true;
        }
    }

    @Override
    public Session findById(String sessionId) {
        Assert.hasText(sessionId, "sessionId must not be null or empty");
        if (!isValidSessionId(sessionId)) {
            return null;
        }
        Path file = resolveSessionFile(sessionId);
        synchronized (lockFor(sessionId)) {
            StoredSessionFile stored = readStoredFile(file);
            return stored != null ? toSession(stored) : null;
        }
    }

    @Override
    public List<Session> findByMetadata(String name, String value) {
        Assert.hasText(name, "name must not be null or empty");
        Assert.notNull(value, "value must not be null");
        List<Session> matches = new ArrayList<>();
        for (StoredSessionFile stored : loadAllStoredFiles()) {
            Session session = toSession(stored);
            Object actual = session.metadata().get(name);
            if (Objects.equals(actual, value)) {
                matches.add(session);
            }
        }
        matches.sort(Comparator.comparing(Session::createdAt).thenComparing(Session::id));
        return List.copyOf(matches);
    }

    @Override
    public void delete(String sessionId) {
        Assert.hasText(sessionId, "sessionId must not be null or empty");
        if (!isValidSessionId(sessionId)) {
            return;
        }
        Path file = resolveSessionFile(sessionId);
        synchronized (lockFor(sessionId)) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed to delete session file: " + file, ex);
            }
        }
    }

    @Override
    public int deleteExpiredSessions(Instant before) {
        Assert.notNull(before, "before must not be null");
        int deleted = 0;
        for (StoredSessionFile stored : loadAllStoredFiles()) {
            if (stored.expiresAt() != null && stored.expiresAt().isBefore(before)) {
                Path file = resolveSessionFile(stored.id());
                synchronized (lockFor(stored.id())) {
                    StoredSessionFile current = readStoredFile(file);
                    if (current != null
                            && current.expiresAt() != null
                            && current.expiresAt().isBefore(before)) {
                        try {
                            if (Files.deleteIfExists(file)) {
                                deleted++;
                            }
                        } catch (IOException ex) {
                            throw new UncheckedIOException("Failed to delete expired session: " + file, ex);
                        }
                    }
                }
            }
        }
        return deleted;
    }

    @Override
    public void appendEvent(SessionEvent event) {
        Assert.notNull(event, "event must not be null");
        String sessionId = event.getSessionId();
        Path file = resolveSessionFile(sessionId);
        synchronized (lockFor(sessionId)) {
            StoredSessionFile stored = readStoredFile(file);
            if (stored == null) {
                throw new IllegalArgumentException("Session not found: " + sessionId);
            }
            for (StoredEvent existing : stored.events()) {
                if (existing.id().equals(event.getId())) {
                    throw new IllegalArgumentException(
                            "Duplicate event id '" + event.getId() + "' for session '" + sessionId + "'");
                }
            }
            List<StoredEvent> updatedEvents = new ArrayList<>(stored.events().size() + 1);
            updatedEvents.addAll(stored.events());
            updatedEvents.add(encodeEvent(event));

            StoredSessionFile updated = new StoredSessionFile(
                    SCHEMA_VERSION,
                    stored.id(),
                    stored.createdAt(),
                    stored.expiresAt(),
                    stored.version() + 1L,
                    stored.metadata(),
                    updatedEvents);
            writeStoredFileAtomic(file, updated);
        }
    }

    @Override
    public boolean appendEvents(String sessionId, List<SessionEvent> events, long expectedVersion) {
        Assert.hasText(sessionId, "sessionId must not be null or empty");
        Assert.notEmpty(events, "events must not be empty");
        Path file = resolveSessionFile(sessionId);
        synchronized (lockFor(sessionId)) {
            StoredSessionFile stored = readStoredFile(file);
            if (stored == null) {
                throw new IllegalArgumentException("Session not found: " + sessionId);
            }
            if (stored.version() != expectedVersion) {
                return false;
            }
            Set<String> seenIds = new HashSet<>(stored.events().size() + events.size());
            for (StoredEvent existing : stored.events()) {
                seenIds.add(existing.id());
            }
            List<StoredEvent> encodedBatch = new ArrayList<>(events.size());
            for (SessionEvent event : events) {
                Assert.isTrue(
                        sessionId.equals(event.getSessionId()),
                        () -> "Event '" + event.getId() + "' does not belong to session '" + sessionId + "'");
                Assert.isTrue(
                        seenIds.add(event.getId()),
                        () -> "Duplicate event id '" + event.getId() + "' for session '" + sessionId + "'");
                encodedBatch.add(encodeEvent(event));
            }
            List<StoredEvent> updatedEvents = new ArrayList<>(stored.events().size() + encodedBatch.size());
            updatedEvents.addAll(stored.events());
            updatedEvents.addAll(encodedBatch);

            StoredSessionFile updated = new StoredSessionFile(
                    SCHEMA_VERSION,
                    stored.id(),
                    stored.createdAt(),
                    stored.expiresAt(),
                    stored.version() + 1L,
                    stored.metadata(),
                    updatedEvents);
            writeStoredFileAtomic(file, updated);
            return true;
        }
    }

    @Override
    public long getEventVersion(String sessionId) {
        Assert.hasText(sessionId, "sessionId must not be null or empty");
        if (!isValidSessionId(sessionId)) {
            return 0L;
        }
        Path file = resolveSessionFile(sessionId);
        synchronized (lockFor(sessionId)) {
            StoredSessionFile stored = readStoredFile(file);
            return stored != null ? stored.version() : 0L;
        }
    }

    @Override
    public List<SessionEvent> findEvents(String sessionId, EventFilter filter) {
        Assert.hasText(sessionId, "sessionId must not be null or empty");
        Assert.notNull(filter, "filter must not be null");
        if (!isValidSessionId(sessionId)) {
            return List.of();
        }
        Path file = resolveSessionFile(sessionId);
        synchronized (lockFor(sessionId)) {
            StoredSessionFile stored = readStoredFile(file);
            if (stored == null) {
                return List.of();
            }
            List<SessionEvent> decoded = decodeEvents(stored.events());
            return filter.apply(decoded);
        }
    }

    /**
     * Lists all persisted sessions sorted by most recent activity first.
     */
    public List<SessionSummary> listSessions() {
        List<SessionSummary> summaries = new ArrayList<>();
        for (StoredSessionFile stored : loadAllStoredFiles()) {
            Session session = toSession(stored);
            List<SessionEvent> events = decodeEvents(stored.events());
            List<SessionEvent> activeEvents = EventFilter.active().apply(events);
            int turnCount = (int) events.stream().filter(SessionEvent::isTurnStart).count();
            boolean compacted = events.stream().anyMatch(e -> EventType.COMPACTION.equals(e.getType()));
            Instant lastActivity = events.isEmpty()
                    ? session.createdAt()
                    : events.getLast().getTimestamp();
            summaries.add(new SessionSummary(
                    session, events.size(), activeEvents.size(), turnCount, lastActivity, compacted));
        }
        summaries.sort(Comparator.comparing(SessionSummary::lastActivityAt)
                .reversed()
                .thenComparing(s -> s.session().id()));
        return List.copyOf(summaries);
    }

    /**
     * Resolves a persisted session by exact ID first, then by unique prefix match.
     */
    public SessionResolution resolveByIdOrPrefix(String idOrPrefix) {
        if (idOrPrefix == null || idOrPrefix.isBlank()) {
            return new SessionResolution.NotFound("");
        }
        String query = idOrPrefix.trim();
        Session exact = findById(query);
        if (exact != null) {
            return new SessionResolution.Found(exact);
        }
        List<Session> matches = listSessions().stream()
                .map(SessionSummary::session)
                .filter(s -> s.id().startsWith(query))
                .toList();
        if (matches.isEmpty()) {
            return new SessionResolution.NotFound(query);
        }
        if (matches.size() == 1) {
            return new SessionResolution.Found(matches.getFirst());
        }
        return new SessionResolution.Ambiguous(query, matches);
    }

    private Object lockFor(String sessionId) {
        return sessionLocks.computeIfAbsent(sessionId, ignored -> new Object());
    }

    private Path resolveSessionFile(String sessionId) {
        Assert.hasText(sessionId, "sessionId must not be null or empty");
        if (!isValidSessionId(sessionId)) {
            throw new IllegalArgumentException(
                    "Invalid sessionId '" + sessionId + "': allowed characters are [A-Za-z0-9._-] without '..'");
        }
        Path candidate = sessionsDir.resolve(sessionId + FILE_EXTENSION).normalize();
        if (!Objects.equals(candidate.getParent(), sessionsDir)) {
            throw new IllegalArgumentException("Session path escapes sessions directory: " + sessionId);
        }
        return candidate;
    }

    private List<StoredSessionFile> loadAllStoredFiles() {
        if (!Files.isDirectory(sessionsDir)) {
            return List.of();
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(sessionsDir)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(FILE_EXTENSION))
                    .toList();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to list session directory: " + sessionsDir, ex);
        }

        List<StoredSessionFile> loaded = new ArrayList<>(files.size());
        for (Path file : files) {
            StoredSessionFile stored = readStoredFile(file);
            if (stored != null && stored.id() != null && !stored.id().isBlank()) {
                loaded.add(stored);
            }
        }
        return loaded;
    }

    private StoredSessionFile readStoredFile(Path file) {
        if (!Files.exists(file)) {
            return null;
        }
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            if (json.isBlank()) {
                return null;
            }
            return jsonMapper.readValue(json, StoredSessionFile.class);
        } catch (Exception ex) {
            logger.warn("Failed to read session file '{}'; ignoring corrupted or unreadable file", file, ex);
            return null;
        }
    }

    private void writeStoredFileAtomic(Path targetFile, StoredSessionFile stored) {
        try {
            Files.createDirectories(sessionsDir);
            String json = jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(stored);
            Path tempFile = sessionsDir.resolve(
                    targetFile.getFileName() + "." + UUID.randomUUID() + ".tmp");
            try {
                Files.writeString(tempFile, json, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE, StandardOpenOption.DSYNC);
                try {
                    Files.move(
                            tempFile,
                            targetFile,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ex) {
                    Files.move(tempFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException ex) {
                Files.deleteIfExists(tempFile);
                throw ex;
            }
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to write session file: " + targetFile, ex);
        }
    }

    private StoredEvent encodeEvent(SessionEvent event) {
        SessionEventCodec.EncodedEvent encoded = codec.encode(event);
        return new StoredEvent(
                event.getId(),
                event.getSessionId(),
                event.getTimestamp(),
                encoded.type().name(),
                encoded.messageType() != null ? encoded.messageType().name() : null,
                encoded.text(),
                encoded.payload(),
                event.getMetadata());
    }

    private List<SessionEvent> decodeEvents(List<StoredEvent> storedEvents) {
        if (storedEvents == null || storedEvents.isEmpty()) {
            return List.of();
        }
        List<SessionEvent> decoded = new ArrayList<>(storedEvents.size());
        for (StoredEvent stored : storedEvents) {
            decoded.add(decodeEvent(stored));
        }
        return List.copyOf(decoded);
    }

    private SessionEvent decodeEvent(StoredEvent stored) {
        EventType eventType = EventType.of(stored.type());
        MessageType messageType =
                stored.messageType() != null && !stored.messageType().isBlank()
                        ? MessageType.valueOf(stored.messageType())
                        : null;
        SessionEventCodec.EncodedEvent encoded = new SessionEventCodec.EncodedEvent(
                eventType, messageType, stored.text(), stored.payload());
        SessionEvent.Builder builder = codec.decode(encoded)
                .id(stored.id())
                .sessionId(stored.sessionId())
                .timestamp(stored.timestamp());
        if (stored.metadata() != null && !stored.metadata().isEmpty()) {
            builder.metadata(stored.metadata());
        }
        return builder.build();
    }

    private static Session toSession(StoredSessionFile stored) {
        Session.Builder builder = Session.builder()
                .id(stored.id())
                .createdAt(stored.createdAt());
        if (stored.expiresAt() != null) {
            builder.expiresAt(stored.expiresAt());
        }
        if (stored.metadata() != null && !stored.metadata().isEmpty()) {
            builder.metadata(stored.metadata());
        }
        return builder.build();
    }
}
