package ao.creativemode.kixi.feed.repository;

import ao.creativemode.kixi.feed.model.Post;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.Attempt;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.Interaction;

import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Collection;

/**
 * Reads behind the recommended feed (kixi#674). Every method is one bounded query: the signals of
 * the viewer, the candidate posts and the candidate statements, each with its counts computed in
 * the same statement, so ranking a page costs a fixed handful of round trips and never one per
 * item. The SQL is held in constants, bound only by parameters, and is pure so it can be checked
 * without a database.
 */
@Repository
public class RecommendedFeedRepository {

    /** How far back the viewer's own signals count. */
    public static final int SIGNAL_DAYS = 45;
    /** How far back a candidate post may be. */
    public static final int POST_DAYS = 30;
    /** How many posts of each source (public, own class) are considered. */
    public static final int POST_CAP = 150;
    /** How many statements of each source (popular, newest, same subject) are considered. */
    public static final int STATEMENT_CAP = 40;
    /** Reports at which a post stops being recommended, well before the auto-hide at five. */
    public static final int REPORT_LIMIT = 2;
    public static final int POPULARITY_DAYS = 14;


    /** Reactions and comments the viewer made on live posts. {@code weight}: reaction 1, comment 2. */
    static final String INTERACTIONS = """
            SELECT p.author_account_id, p.type, COALESCE(NULLIF(TRIM(p.subject), ''), su.name) AS subject,
                   sim.statement_id, e.weight, CAST(EXTRACT(EPOCH FROM e.at) AS DOUBLE PRECISION) AS at_epoch
              FROM (
                    SELECT post_id, 1.0 AS weight, created_at AS at
                      FROM post_reactions
                     WHERE account_id = :viewer AND created_at > NOW() - make_interval(days => :days)
                    UNION ALL
                    SELECT post_id, 2.0 AS weight, created_at AS at
                      FROM post_comments
                     WHERE author_account_id = :viewer AND deleted_at IS NULL
                       AND created_at > NOW() - make_interval(days => :days)
                   ) e
              JOIN posts p ON p.id = e.post_id AND p.deleted_at IS NULL
              LEFT JOIN simulations sim ON sim.id = p.simulation_id
              LEFT JOIN statements st ON st.id = sim.statement_id
              LEFT JOIN subjects su ON su.id = st.subject_id
             WHERE p.author_account_id <> :viewer
             ORDER BY e.at DESC
             LIMIT 300
            """;

    /** The viewer's attempts at statements, newest first. */
    static final String ATTEMPTS = """
            SELECT s.statement_id, st.title, st.subject_id, su.name AS subject,
                   (s.status = 'FINISHED') AS finished,
                   CAST(EXTRACT(EPOCH FROM s.started_at) AS DOUBLE PRECISION) AS at_epoch
              FROM simulations s
              JOIN statements st ON st.id = s.statement_id AND st.deleted_at IS NULL
              LEFT JOIN subjects su ON su.id = st.subject_id
             WHERE s.account_id = :viewer AND s.deleted_at IS NULL AND s.status <> 'CANCELLED'
               AND s.started_at > NOW() - make_interval(days => :days)
             ORDER BY s.started_at DESC
             LIMIT 300
            """;

    static final String FRIENDS = """
            SELECT CASE WHEN account_low = :viewer THEN account_high ELSE account_low END AS friend_id
              FROM friendships
             WHERE status = 'ACCEPTED' AND deleted_at IS NULL
               AND (account_low = :viewer OR account_high = :viewer)
            """;

    /**
     * Candidate posts: the newest public ones plus the newest of the viewer's own classes, each source
     * capped on its own index, then filtered. A post is out when it is the viewer's, hidden, deleted, from
     * a blocked account (either direction) or reported {@value #REPORT_LIMIT} times. Counts come in the same
     * statement. {@code shared_publicly} is the author's explicit choice to leave the school. A share (kixi#700)
     * is a candidate like any post of its sharer, and only when its original is public or in one of the viewer's
     * classes, so a share never carries an original to someone who could not see it; it is ranked by the original's
     * subject and statement.
     */
    static final String POST_CANDIDATES = """
            WITH ids AS (
                (SELECT p.id FROM posts p
                  WHERE p.shared_publicly AND p.deleted_at IS NULL AND p.is_hidden = FALSE
                    AND p.author_account_id <> :viewer
                    AND p.created_at > NOW() - make_interval(days => :days)
                  ORDER BY p.created_at DESC, p.id DESC LIMIT :cap)
                UNION
                (SELECT p.id FROM posts p
                  WHERE p.class_id = ANY(:classIds) AND p.deleted_at IS NULL AND p.is_hidden = FALSE
                    AND p.author_account_id <> :viewer
                    AND p.created_at > NOW() - make_interval(days => :days)
                  ORDER BY p.created_at DESC, p.id DESC LIMIT :cap)
            )
            SELECT p.*,
                   sim.statement_id AS statement_id,
                   COALESCE(NULLIF(TRIM(COALESCE(orig.subject, p.subject)), ''), su.name) AS subject_name,
                   (SELECT COUNT(*) FROM post_reactions r WHERE r.post_id = p.id) AS reaction_count,
                   (SELECT COUNT(*) FROM post_comments k
                     WHERE k.post_id = p.id AND k.is_hidden = FALSE AND k.deleted_at IS NULL) AS comment_count,
                   EXISTS (SELECT 1 FROM post_comments k
                            WHERE k.post_id = p.id AND k.is_accepted AND k.is_hidden = FALSE AND k.deleted_at IS NULL) AS accepted,
                   EXISTS (SELECT 1 FROM post_reactions r WHERE r.post_id = p.id AND r.account_id = :viewer) AS has_reacted
              FROM ids
              JOIN posts p ON p.id = ids.id
              LEFT JOIN posts orig ON orig.id = p.shared_post_id
              LEFT JOIN simulations sim ON sim.id = COALESCE(orig.simulation_id, p.simulation_id)
              LEFT JOIN statements st ON st.id = sim.statement_id
              LEFT JOIN subjects su ON su.id = st.subject_id
             WHERE NOT EXISTS (SELECT 1 FROM moderation_blocks blk
                                WHERE blk.account_low = LEAST(p.author_account_id, CAST(:viewer AS bigint))
                                  AND blk.account_high = GREATEST(p.author_account_id, CAST(:viewer AS bigint)))
               AND (SELECT COUNT(*) FROM post_reports rep WHERE rep.post_id = p.id) < :reportLimit
               AND %s
             ORDER BY p.created_at DESC, p.id DESC
            """.formatted(PostFeedRepository.shareVisible(
            "p", "CAST(:viewer AS bigint)", "(o.shared_publicly OR o.class_id = ANY(:classIds))"));

    /**
     * Candidate statements: the most tried recently, the newest and the newest of the subjects the viewer
     * practises. Only visible, live statements, the same set the public catalog lists. The viewer's own
     * latest attempt status comes along.
     */
    static final String STATEMENT_CANDIDATES = """
            WITH pop AS (
                SELECT statement_id, COUNT(*) AS attempts
                  FROM simulations
                 WHERE deleted_at IS NULL AND status <> 'CANCELLED'
                   AND started_at > NOW() - make_interval(days => :popularityDays)
                 GROUP BY statement_id
            ),
            ids AS (
                (SELECT s.id FROM statements s JOIN pop ON pop.statement_id = s.id
                  WHERE s.deleted_at IS NULL AND s.visible = TRUE
                  ORDER BY pop.attempts DESC, s.id DESC LIMIT :cap)
                UNION
                (SELECT s.id FROM statements s
                  WHERE s.deleted_at IS NULL AND s.visible = TRUE
                  ORDER BY s.created_at DESC, s.id DESC LIMIT :cap)
                UNION
                (SELECT s.id FROM statements s
                  WHERE s.deleted_at IS NULL AND s.visible = TRUE AND s.subject_id = ANY(:subjectIds)
                  ORDER BY s.created_at DESC, s.id DESC LIMIT :cap)
            )
            SELECT s.id, s.title, s.exam_type, su.name AS subject_name, inst.name AS school_name,
                   COALESCE(s.institution_id, cl.institution_id, co.institution_id) AS institution_id,
                   CAST(EXTRACT(EPOCH FROM s.created_at) AS DOUBLE PRECISION) AS created_epoch,
                   COALESCE(pop.attempts, 0) AS recent_attempts,
                   (SELECT CASE WHEN m.status = 'FINISHED' THEN 'FINISHED' ELSE 'IN_PROGRESS' END
                      FROM simulations m
                     WHERE m.statement_id = s.id AND m.account_id = :viewer AND m.deleted_at IS NULL
                       AND m.status <> 'CANCELLED'
                     ORDER BY (m.status = 'IN_PROGRESS') DESC, m.started_at DESC LIMIT 1) AS my_status
              FROM ids
              JOIN statements s ON s.id = ids.id
              LEFT JOIN pop ON pop.statement_id = s.id
              LEFT JOIN classes cl ON cl.id = s.class_id
              LEFT JOIN courses co ON co.id = COALESCE(s.course_id, cl.course_id)
              LEFT JOIN subjects su ON su.id = s.subject_id
              LEFT JOIN institutions inst ON inst.id = COALESCE(s.institution_id, cl.institution_id, co.institution_id)
             ORDER BY s.id
            """;

    private final DatabaseClient databaseClient;

    public RecommendedFeedRepository(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    public Flux<Interaction> interactionsOf(Long viewerAccountId) {
        return databaseClient.sql(INTERACTIONS)
                .bind("viewer", viewerAccountId)
                .bind("days", SIGNAL_DAYS)
                .map((row, metadata) -> new Interaction(
                        row.get("author_account_id", Long.class),
                        row.get("type", String.class),
                        row.get("subject", String.class),
                        row.get("statement_id", Long.class),
                        ((Number) row.get("weight")).doubleValue(),
                        instant(row, "at_epoch")))
                .all();
    }

    /** The viewer's attempts, with the subject id they belong to (for the candidate query). */
    public Flux<AttemptRow> attemptsOf(Long viewerAccountId) {
        return databaseClient.sql(ATTEMPTS)
                .bind("viewer", viewerAccountId)
                .bind("days", SIGNAL_DAYS)
                .map((row, metadata) -> new AttemptRow(
                        new Attempt(
                                row.get("statement_id", Long.class),
                                row.get("title", String.class),
                                row.get("subject", String.class),
                                Boolean.TRUE.equals(row.get("finished", Boolean.class)),
                                instant(row, "at_epoch")),
                        row.get("subject_id", Long.class)))
                .all();
    }

    public Flux<Long> friendsOf(Long viewerAccountId) {
        return databaseClient.sql(FRIENDS)
                .bind("viewer", viewerAccountId)
                .map((row, metadata) -> row.get("friend_id", Long.class))
                .all();
    }

    public Flux<PostRow> postCandidates(Long viewerAccountId, Collection<Long> classIds) {
        return databaseClient.sql(POST_CANDIDATES)
                .bind("viewer", viewerAccountId)
                .bind("classIds", classIds.toArray(Long[]::new))
                .bind("days", POST_DAYS)
                .bind("cap", POST_CAP)
                .bind("reportLimit", REPORT_LIMIT)
                .bind("shareReportLimit", REPORT_LIMIT)
                .map((row, metadata) -> new PostRow(
                        PostFeedRepository.rowToPost(row),
                        row.get("statement_id", Long.class),
                        row.get("subject_name", String.class),
                        ((Number) row.get("reaction_count")).longValue(),
                        ((Number) row.get("comment_count")).longValue(),
                        Boolean.TRUE.equals(row.get("accepted", Boolean.class)),
                        Boolean.TRUE.equals(row.get("has_reacted", Boolean.class))))
                .all();
    }

    public Flux<StatementRow> statementCandidates(Long viewerAccountId, Collection<Long> subjectIds) {
        return databaseClient.sql(STATEMENT_CANDIDATES)
                .bind("viewer", viewerAccountId)
                .bind("subjectIds", subjectIds.toArray(Long[]::new))
                .bind("popularityDays", POPULARITY_DAYS)
                .bind("cap", STATEMENT_CAP)
                .map((row, metadata) -> new StatementRow(
                        row.get("id", Long.class),
                        row.get("title", String.class),
                        row.get("exam_type", String.class),
                        row.get("subject_name", String.class),
                        row.get("school_name", String.class),
                        row.get("institution_id", Long.class),
                        instant(row, "created_epoch"),
                        ((Number) row.get("recent_attempts")).longValue(),
                        row.get("my_status", String.class)))
                .all();
    }

    private static Instant instant(Row row, String column) {
        Number epoch = (Number) row.get(column);
        return epoch == null ? null : Instant.ofEpochMilli((long) (epoch.doubleValue() * 1000));
    }

    public record AttemptRow(Attempt attempt, Long subjectId) { }

    public record PostRow(
            Post post, Long statementId, String subject, long reactions, long comments,
            boolean acceptedAnswer, boolean hasReacted) { }

    public record StatementRow(
            Long id, String title, String examType, String subject, String schoolName, Long institutionId,
            Instant createdAt, long recentAttempts, String myStatus) { }

}
