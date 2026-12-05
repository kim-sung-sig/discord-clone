package com.example.discord.thread;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@ActiveProfiles("postgres")
@EnabledIfEnvironmentVariable(named = "DISCORD_RUN_POSTGRES_TESTS", matches = "true")
class PostgresThreadServiceTest {
    private static final UUID GUILD_ID = UUID.fromString("00000000-0000-0000-0000-000000000101");
    private static final UUID PARENT_CHANNEL_ID = UUID.fromString("00000000-0000-0000-0000-000000000102");
    private static final UUID FORUM_CHANNEL_ID = UUID.fromString("00000000-0000-0000-0000-000000000103");
    private static final UUID AUTHOR_ID = UUID.fromString("00000000-0000-0000-0000-000000000104");

    @Autowired
    private HikariDataSource dataSource;

    @Autowired
    private ThreadService threadService;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @AfterEach
    void cleanUp() throws SQLException {
        try (Connection connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM thread_post_tags");
            statement.executeUpdate("DELETE FROM forum_tags");
            statement.executeUpdate("DELETE FROM thread_messages");
            statement.executeUpdate("DELETE FROM threads");
        }
    }

    @Test
    void persistsThreadLifecycleWritesAndExpiration() {
        MutableClock clock = new MutableClock(Instant.parse("2026-05-14T00:00:00Z"));
        JdbcThreadService service = new JdbcThreadService(dataSource, clock);
        ThreadChannel thread = service.createThread(new CreateThreadCommand(
            GUILD_ID, PARENT_CHANNEL_ID, AUTHOR_ID, "support", ThreadType.PUBLIC, 60
        ));

        clock.advance(Duration.ofSeconds(1));
        assertThat(service.archive(GUILD_ID, thread.id()).archived()).isTrue();
        clock.advance(Duration.ofSeconds(1));
        assertThat(service.reopen(GUILD_ID, thread.id()).archived()).isFalse();
        assertThat(service.write(new ThreadWriteCommand(GUILD_ID, thread.id(), AUTHOR_ID, "allowed")).threadId())
            .isEqualTo(thread.id());

        clock.advance(Duration.ofMinutes(60));
        assertThat(service.archiveExpired()).isEqualTo(1);
        assertThat(service.thread(GUILD_ID, thread.id()).archived()).isTrue();
    }

    @Test
    void preservesArchivedWriteAndForumTagValidation() {
        ThreadChannel thread = threadService.createThread(new CreateThreadCommand(
            GUILD_ID, PARENT_CHANNEL_ID, AUTHOR_ID, "release", ThreadType.PUBLIC, 60
        ));
        threadService.archive(GUILD_ID, thread.id());

        assertThatThrownBy(() -> threadService.write(new ThreadWriteCommand(GUILD_ID, thread.id(), AUTHOR_ID, "blocked")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("archived");
        assertThatThrownBy(() -> threadService.createForumPost(new CreateForumPostCommand(
            GUILD_ID, FORUM_CHANNEL_ID, AUTHOR_ID, "untagged", List.of(), 60
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tag");
        ForumTag foreignTag = threadService.createForumTag(GUILD_ID, UUID.randomUUID(), "other forum");
        assertThatThrownBy(() -> threadService.createForumPost(forumPost(List.of(foreignTag.id()))))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("forum post requires allowed tag");
        assertForumPostAbsent(foreignTag.id());
    }

    @Test
    void commitsForumPostAndTagLinkTogetherAndArchivesOnSchedule() {
        ForumTag tag = threadService.createForumTag(GUILD_ID, FORUM_CHANNEL_ID, "help");

        int autoArchiveMinutes = 37;
        ForumPost post = threadService.createForumPost(new CreateForumPostCommand(
            GUILD_ID, FORUM_CHANNEL_ID, AUTHOR_ID, "tagged question", List.of(tag.id()), autoArchiveMinutes
        ));

        assertThat(post.tagIds()).containsExactly(tag.id());
        assertThat(jdbc.queryForList(
            "select id from threads where parent_channel_id = ?", UUID.class, FORUM_CHANNEL_ID
        )).containsExactly(post.thread().id());
        assertThat(jdbc.queryForList(
            "select tag_id from thread_post_tags where thread_id = ?", UUID.class, post.thread().id()
        )).containsExactly(tag.id());

        ThreadChannel persisted = threadService.thread(GUILD_ID, post.thread().id());
        assertThat(persisted.autoArchiveMinutes()).isEqualTo(autoArchiveMinutes);
        assertThat(persisted.type()).isEqualTo(ThreadType.PUBLIC);
        assertThat(persisted.archived()).isFalse();

        Instant expiresAt = persisted.lastActivityAt().plus(Duration.ofMinutes(autoArchiveMinutes));
        JdbcThreadService expirationService = new JdbcThreadService(dataSource, Clock.fixed(expiresAt, ZoneOffset.UTC));
        expirationService.archiveExpired();
        assertThat(threadService.thread(GUILD_ID, persisted.id()).archived()).isTrue();
    }

    @Test
    void rollsBackForumPostWhenTagLinkBatchFails() {
        ForumTag tag = threadService.createForumTag(GUILD_ID, FORUM_CHANNEL_ID, "help");

        assertThatThrownBy(() -> threadService.createForumPost(forumPost(List.of(tag.id(), tag.id()))))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("failed to create forum post")
            .cause().isInstanceOfSatisfying(SQLException.class,
                exception -> assertThat(exception.getSQLState()).isEqualTo("23505"));

        assertForumPostAbsent(tag.id());
    }

    @Test
    void participatesInOuterSpringTransaction() {
        ForumTag tag = threadService.createForumTag(GUILD_ID, FORUM_CHANNEL_ID, "help");

        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            threadService.createForumPost(forumPost(List.of(tag.id())));
            status.setRollbackOnly();
        });

        assertForumPostAbsent(tag.id());
    }

    private static CreateForumPostCommand forumPost(List<UUID> tags) {
        return new CreateForumPostCommand(GUILD_ID, FORUM_CHANNEL_ID, AUTHOR_ID, "tagged question", tags, 60);
    }

    private void assertForumPostAbsent(UUID tagId) {
        var observer = new JdbcTemplate(new DriverManagerDataSource(
            dataSource.getJdbcUrl(), dataSource.getUsername(), dataSource.getPassword()
        ));
        assertThat(observer.queryForList(
            "select id from threads where parent_channel_id = ?", UUID.class, FORUM_CHANNEL_ID
        )).isEmpty();
        assertThat(observer.queryForList(
            "select thread_id from thread_post_tags where tag_id = ?", UUID.class, tagId
        )).isEmpty();
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) { this.instant = instant; }
        void advance(Duration duration) { instant = instant.plus(duration); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
