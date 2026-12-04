package ao.creativemode.kixi.feed.repository;

import ao.creativemode.kixi.feed.model.Post;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer.FeedScope;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The feed listing and its moderation queue, both scoped by {@link FeedScope}.
 *
 * <p>A derived Spring Data query cannot bind the caller's authorized
 * class/course/school-year ids as a SQL array, so this reads the posts table
 * directly, the way {@code LeaderboardRepository} does for the same reason.
 * The SQL is built by a pure static method so the scoping can be checked
 * without a database.</p>
 */
@Repository
public class PostFeedRepository {

    private final DatabaseClient databaseClient;

    public PostFeedRepository(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    /** The feed a caller may see, newest first, optionally narrowed to one class/course/year inside their scope. */
    public Flux<Post> findFeed(FeedScope scope, Long viewerAccountId, Long schoolYearId, Long courseId, Long classId, int limit, long offset) {
        Sql sql = feedSql(scope, viewerAccountId, schoolYearId, courseId, classId, limit, offset);
        return bindAll(databaseClient.sql(sql.statement()), sql.binds())
                .map((row, metadata) -> rowToPost(row))
                .all();
    }

    /** How many posts a {@link #findFeed} call with the same filters would page over. */
    public Mono<Long> countFeed(FeedScope scope, Long viewerAccountId, Long schoolYearId, Long courseId, Long classId) {
        Sql sql = countSql(scope, viewerAccountId, schoolYearId, courseId, classId);
        return bindAll(databaseClient.sql(sql.statement()), sql.binds())
                .map((row, metadata) -> ((Number) row.get("total")).longValue())
                .one()
                .defaultIfEmpty(0L);
    }

    /**
     * Rewrites the mutable figures of a published simulation card (kixi#464).
     * The score can change after the teacher corrects an open answer, and the
     * pending count follows it so the card stops calling a settled score
     * provisional. A deleted or never-published attempt simply updates no rows.
     */
    public Mono<Void> updateShowcase(Long simulationId, double finalScore, int pendingReviewCount) {
        Sql sql = updateShowcaseSql(simulationId, finalScore, pendingReviewCount);
        return bindAll(databaseClient.sql(sql.statement()), sql.binds())
                .fetch().rowsUpdated()
                .then();
    }

    /** Posts with at least one report, inside the classes a moderator may act on. */
    public Flux<ReportedPost> findReported(Set<Long> classIds) {
        String statement = """
                SELECT p.id, p.author_account_id, p.class_id, p.content, p.is_hidden, p.created_at,
                       COUNT(r.id) AS report_count
                  FROM posts p
                  JOIN post_reports r ON r.post_id = p.id
                 WHERE p.deleted_at IS NULL AND p.class_id = ANY(:classIds)
                 GROUP BY p.id, p.author_account_id, p.class_id, p.content, p.is_hidden, p.created_at
                 ORDER BY report_count DESC, p.created_at DESC
                """;
        return databaseClient.sql(statement)
                .bind("classIds", classIds.toArray(Long[]::new))
                .map((row, metadata) -> rowToReportedPost(row))
                .all();
    }

    /** Every reported post, for an ADMIN who moderates across every school. */
    public Flux<ReportedPost> findAllReported() {
        String statement = """
                SELECT p.id, p.author_account_id, p.class_id, p.content, p.is_hidden, p.created_at,
                       COUNT(r.id) AS report_count
                  FROM posts p
                  JOIN post_reports r ON r.post_id = p.id
                 WHERE p.deleted_at IS NULL
                 GROUP BY p.id, p.author_account_id, p.class_id, p.content, p.is_hidden, p.created_at
                 ORDER BY report_count DESC, p.created_at DESC
                """;
        return databaseClient.sql(statement)
                .map((row, metadata) -> rowToReportedPost(row))
                .all();
    }

    private static ReportedPost rowToReportedPost(io.r2dbc.spi.Row row) {
        return new ReportedPost(
                row.get("id", Long.class),
                row.get("author_account_id", Long.class),
                row.get("class_id", Long.class),
                row.get("content", String.class),
                Boolean.TRUE.equals(row.get("is_hidden", Boolean.class)),
                ((Number) row.get("report_count")).longValue(),
                row.get("created_at", java.time.LocalDateTime.class));
    }

    public record ReportedPost(
            Long postId, Long authorAccountId, Long classId, String content,
            boolean isHidden, long reportCount, java.time.LocalDateTime createdAt) { }

    static Sql feedSql(FeedScope scope, Long viewerAccountId, Long schoolYearId, Long courseId, Long classId, int limit, long offset) {
        Map<String, Object> binds = new LinkedHashMap<>();
        String where = scopeWhere(scope, viewerAccountId, schoolYearId, courseId, classId, binds);
        binds.put("limit", limit);
        binds.put("offset", offset);
        String statement = "SELECT * FROM posts WHERE " + where
                + " ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset";
        return new Sql(statement, binds);
    }

    static Sql countSql(FeedScope scope, Long viewerAccountId, Long schoolYearId, Long courseId, Long classId) {
        Map<String, Object> binds = new LinkedHashMap<>();
        String where = scopeWhere(scope, viewerAccountId, schoolYearId, courseId, classId, binds);
        return new Sql("SELECT COUNT(*) AS total FROM posts WHERE " + where, binds);
    }

    /**
     * One row at most: the V46 unique index allows a single live publication
     * for an attempt, and {@code deleted_at IS NULL} leaves a deleted card
     * alone rather than reviving it.
     */
    static Sql updateShowcaseSql(Long simulationId, double finalScore, int pendingReviewCount) {
        Map<String, Object> binds = new LinkedHashMap<>();
        binds.put("simulationId", simulationId);
        binds.put("finalScore", finalScore);
        binds.put("pendingReviewCount", pendingReviewCount);
        String statement = "UPDATE posts SET final_score = :finalScore, "
                + "pending_review_count = :pendingReviewCount, updated_at = CURRENT_TIMESTAMP "
                + "WHERE simulation_id = :simulationId AND deleted_at IS NULL";
        return new Sql(statement, binds);
    }

    /**
     * Every clause here is mandatory, not optional like {@code LeaderboardRepository}'s
     * filters: the scope sets come from the server, never the caller, and an empty
     * scope must yield zero rows rather than an unfiltered table.
     */
    private static String scopeWhere(
            FeedScope scope, Long viewerAccountId, Long schoolYearId, Long courseId, Long classId,
            Map<String, Object> binds) {
        List<String> where = new ArrayList<>();
        where.add("is_hidden = false");
        where.add("deleted_at IS NULL");
        // A block hides the author's posts from the viewer and the viewer's from the author.
        where.add("NOT EXISTS (SELECT 1 FROM moderation_blocks blk "
                + "WHERE blk.account_low = LEAST(posts.author_account_id, CAST(:viewerAccountId AS bigint)) "
                + "AND blk.account_high = GREATEST(posts.author_account_id, CAST(:viewerAccountId AS bigint)))");
        binds.put("viewerAccountId", viewerAccountId);
        where.add("institution_id = ANY(:institutionIds)");
        // Course and school year are matched together with their institution, never
        // from flat sets: a course id held in school A must not open school B's posts.
        where.add("(class_id = ANY(:classIds) OR " + placementCover("posts") + ")");
        binds.put("institutionIds", toArray(scope.institutionIds()));
        binds.put("classIds", toArray(scope.classIds()));
        List<FeedScopeAuthorizer.Placement> placements = List.copyOf(scope.placements());
        binds.put("placementInstitutionIds", placements.stream().map(FeedScopeAuthorizer.Placement::institutionId).toArray(Long[]::new));
        binds.put("placementCourseIds", placements.stream().map(FeedScopeAuthorizer.Placement::courseId).toArray(Long[]::new));
        binds.put("placementSchoolYearIds", placements.stream().map(FeedScopeAuthorizer.Placement::schoolYearId).toArray(Long[]::new));

        // Optional narrowing the caller asked for. The service has already checked
        // each of these against the scope above, so this can only narrow, never widen.
        if (classId != null) {
            where.add("class_id = :classId");
            binds.put("classId", classId);
        }
        if (courseId != null) {
            where.add("course_id = :courseId");
            binds.put("courseId", courseId);
        }
        if (schoolYearId != null) {
            where.add("school_year_id = :schoolYearId");
            binds.put("schoolYearId", schoolYearId);
        }
        // A share is only seen by whoever could see the original too (kixi#700).
        where.add(shareVisible(
                "posts", "CAST(:viewerAccountId AS bigint)",
                "(o.shared_publicly OR (o.institution_id = ANY(:institutionIds) AND (o.class_id = ANY(:classIds) OR "
                        + placementCover("o") + ")))"));
        binds.put("shareReportLimit", SHARE_REPORT_LIMIT);
        return String.join(" AND ", where);
    }

    /** Reports at which an embedded original is shown as unavailable; the same limit the recommended feed uses. */
    public static final int SHARE_REPORT_LIMIT = 2;

    /** The held course/school-year placements that reach the post aliased {@code alias}. */
    static String placementCover(String alias) {
        return "EXISTS (SELECT 1 FROM unnest("
                + ":placementInstitutionIds::bigint[], :placementCourseIds::bigint[], :placementSchoolYearIds::bigint[]) "
                + "AS held(institution_id, course_id, school_year_id) "
                + "WHERE held.institution_id = " + alias + ".institution_id "
                + "AND (held.course_id = " + alias + ".course_id OR held.school_year_id = " + alias + ".school_year_id))";
    }

    /**
     * The clause that lets a SHARE or QUOTE (aliased {@code share}) through: its original (aliased {@code o}) must be
     * one the viewer may see ({@code originalReach}), not blocked with the viewer, and, for a simple share, still
     * live: not deleted, not hidden and not reported {@value #SHARE_REPORT_LIMIT} times. A quote outlives its
     * original and then shows the «Esta publicação já não está disponível» placeholder; a simple share has nothing
     * else to show and leaves the feed (the logical cascade).
     */
    public static String shareVisible(String share, String viewerAsBigint, String originalReach) {
        return "(" + share + ".shared_post_id IS NULL OR EXISTS (SELECT 1 FROM posts o WHERE o.id = " + share + ".shared_post_id "
                + "AND " + originalReach + " "
                + "AND NOT EXISTS (SELECT 1 FROM moderation_blocks ob "
                + "WHERE ob.account_low = LEAST(o.author_account_id, " + viewerAsBigint + ") "
                + "AND ob.account_high = GREATEST(o.author_account_id, " + viewerAsBigint + ")) "
                + "AND (" + share + ".type = 'quote' OR (o.deleted_at IS NULL AND o.is_hidden = FALSE "
                + "AND (SELECT COUNT(*) FROM post_reports orr WHERE orr.post_id = o.id) < :shareReportLimit))))";
    }

    private static Long[] toArray(Set<Long> ids) {
        // An empty array still binds a valid, typed Postgres array, and ANY() over
        // it is simply never true - the scope-less caller sees nothing, no error.
        return ids.toArray(Long[]::new);
    }

    static Post rowToPost(io.r2dbc.spi.Row row) {
        return Post.builder()
                .id(row.get("id", Long.class))
                .authorAccountId(row.get("author_account_id", Long.class))
                .institutionId(row.get("institution_id", Long.class))
                .schoolYearId(row.get("school_year_id", Long.class))
                .courseId(row.get("course_id", Long.class))
                .classId(row.get("class_id", Long.class))
                .type(row.get("type", String.class))
                .title(row.get("title", String.class))
                .content(row.get("content", String.class))
                .blocks(row.get("blocks", String.class))
                .simulationId(row.get("simulation_id", Long.class))
                .statementTitle(row.get("statement_title", String.class))
                .schoolName(row.get("school_name", String.class))
                .finalScore(row.get("final_score", Double.class))
                .maxScore(row.get("max_score", Double.class))
                .correctAnswers(row.get("correct_answers", Integer.class))
                .totalQuestions(row.get("total_questions", Integer.class))
                .timeSpentSeconds(row.get("time_spent_seconds", Integer.class))
                .pendingReviewCount(row.get("pending_review_count", Integer.class))
                .paperKind(row.get("paper_kind", String.class))
                .grade(row.get("grade", String.class))
                .subject(row.get("subject", String.class))
                .durationMinutes(row.get("duration_minutes", Integer.class))
                .schoolYear(row.get("school_year", String.class))
                .variant(row.get("variant", String.class))
                .isAutoGenerated(row.get("is_auto_generated", Boolean.class))
                .isHidden(row.get("is_hidden", Boolean.class))
                .hiddenByAccountId(row.get("hidden_by_account_id", Long.class))
                .hiddenAt(row.get("hidden_at", java.time.LocalDateTime.class))
                .createdAt(row.get("created_at", java.time.LocalDateTime.class))
                .updatedAt(row.get("updated_at", java.time.LocalDateTime.class))
                .editedAt(row.get("edited_at", java.time.LocalDateTime.class))
                .showScore(row.get("show_score", Boolean.class))
                .sharedPublicly(row.get("shared_publicly", Boolean.class))
                .sharedPostId(row.get("shared_post_id", Long.class))
                .deletedAt(row.get("deleted_at", java.time.LocalDateTime.class))
                .build();
    }

    private static DatabaseClient.GenericExecuteSpec bindAll(
            DatabaseClient.GenericExecuteSpec spec, Map<String, Object> binds) {
        for (Map.Entry<String, Object> bind : binds.entrySet()) {
            spec = spec.bind(bind.getKey(), bind.getValue());
        }
        return spec;
    }

    record Sql(String statement, Map<String, Object> binds) { }
}
