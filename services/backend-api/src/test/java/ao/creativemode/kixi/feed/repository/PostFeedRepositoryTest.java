package ao.creativemode.kixi.feed.repository;

import ao.creativemode.kixi.feed.repository.PostFeedRepository.Sql;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer.FeedScope;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The SQL behind the feed is checked here without a database, following
 * {@code LeaderboardRepositoryTest}: above all, that the scope the server
 * resolved is what gates every row, never an id the caller supplied on its
 * own (issue #120, review points 3 and 5).
 */
class PostFeedRepositoryTest {

    private static final FeedScope SCOPE = new FeedScope(
            Set.of(1L), Set.of(10L), Set.of(20L), Set.of(2026L));

    @Test
    void aBlockBetweenViewerAndAuthorHidesThePostInTheFeedAndTheCount() {
        Sql feed = PostFeedRepository.feedSql(SCOPE, 7L, null, null, null, 10, 0);
        Sql count = PostFeedRepository.countSql(SCOPE, 7L, null, null, null);

        for (Sql sql : new Sql[]{feed, count}) {
            assertThat(sql.statement()).contains("NOT EXISTS (SELECT 1 FROM moderation_blocks");
            assertThat(sql.binds()).containsEntry("viewerAccountId", 7L);
        }
    }

    @Test
    void institutionIsAlwaysTheHardGate() {
        Sql sql = PostFeedRepository.feedSql(SCOPE, 7L, null, null, null, 10, 0);

        assertThat(sql.statement()).contains("institution_id = ANY(:institutionIds)");
        assertThat((Long[]) sql.binds().get("institutionIds")).containsExactly(1L);
    }

    @Test
    void withoutNarrowingTheClassCourseAndSchoolYearSetsStillGateTheRows() {
        Sql sql = PostFeedRepository.feedSql(SCOPE, 7L, null, null, null, 10, 0);

        assertThat(sql.statement())
                .contains("class_id = ANY(:classIds)")
                .contains("held.institution_id = posts.institution_id")
                .contains("held.course_id = posts.course_id")
                .contains("held.school_year_id = posts.school_year_id");
        assertThat((Long[]) sql.binds().get("classIds")).containsExactly(10L);
        assertThat((Long[]) sql.binds().get("placementCourseIds")).containsExactlyInAnyOrder(20L, null);
        assertThat((Long[]) sql.binds().get("placementSchoolYearIds")).containsExactlyInAnyOrder(null, 2026L);
    }

    @Test
    void anEmptyScopeBindsEmptyArraysRatherThanDroppingTheFilter() {
        Sql sql = PostFeedRepository.feedSql(FeedScope.NONE, 7L, null, null, null, 10, 0);

        assertThat((Long[]) sql.binds().get("institutionIds")).isEmpty();
        assertThat((Long[]) sql.binds().get("classIds")).isEmpty();
    }

    @Test
    void aRequestedClassNarrowsButDoesNotReplaceTheScope() {
        Sql sql = PostFeedRepository.feedSql(SCOPE, 7L, null, null, 10L, 10, 0);

        assertThat(sql.statement())
                .contains("institution_id = ANY(:institutionIds)")
                .contains("class_id = :classId");
        assertThat(sql.binds()).containsEntry("classId", 10L);
    }

    @Test
    void hiddenAndDeletedPostsAreNeverReturned() {
        Sql sql = PostFeedRepository.feedSql(SCOPE, 7L, null, null, null, 10, 0);

        assertThat(sql.statement())
                .contains("is_hidden = false")
                .contains("deleted_at IS NULL");
    }

    @Test
    void feedIsOrderedNewestFirstWithATiebreaker() {
        Sql sql = PostFeedRepository.feedSql(SCOPE, 7L, null, null, null, 10, 0);

        assertThat(sql.statement()).contains("ORDER BY created_at DESC, id DESC");
    }

    @Test
    void countUsesTheSameScopeAsTheFeed() {
        Sql countSql = PostFeedRepository.countSql(SCOPE, 7L, null, 20L, null);

        assertThat(countSql.statement())
                .contains("SELECT COUNT(*)")
                .contains("institution_id = ANY(:institutionIds)")
                .contains("course_id = :courseId")
                .doesNotContain("LIMIT");
        assertThat((Long[]) countSql.binds().get("institutionIds")).containsExactly(1L);
        assertThat(countSql.binds()).containsEntry("courseId", 20L);
    }

    @Test
    void theFeedRowKeepsTheBlocksOfABuiltPost() {
        io.r2dbc.spi.Row row = org.mockito.Mockito.mock(io.r2dbc.spi.Row.class);
        org.mockito.Mockito.when(row.get(org.mockito.ArgumentMatchers.eq("blocks"), org.mockito.ArgumentMatchers.eq(String.class)))
                .thenReturn("[{\"type\":\"text\",\"text\":\"ola\"}]");

        assertThat(PostFeedRepository.rowToPost(row).getBlocks()).contains("\"type\":\"text\"");
    }

    @Test
    void theFeedRowKeepsThePendingReviewCountOfASimulationCard() {
        io.r2dbc.spi.Row row = org.mockito.Mockito.mock(io.r2dbc.spi.Row.class);
        org.mockito.Mockito.when(row.get(org.mockito.ArgumentMatchers.eq("pending_review_count"),
                        org.mockito.ArgumentMatchers.eq(Integer.class)))
                .thenReturn(2);

        assertThat(PostFeedRepository.rowToPost(row).getPendingReviewCount()).isEqualTo(2);
    }

    @Test
    void refreshingAPublishedCardTouchesOnlyItsLiveRowAndOnlyTheMutableFigures() {
        Sql sql = PostFeedRepository.updateShowcaseSql(77L, 13.0, 1);

        assertThat(sql.statement())
                .contains("SET final_score = :finalScore")
                .contains("pending_review_count = :pendingReviewCount")
                .contains("WHERE simulation_id = :simulationId")
                .contains("deleted_at IS NULL");
        assertThat(sql.binds())
                .containsEntry("simulationId", 77L)
                .containsEntry("finalScore", 13.0)
                .containsEntry("pendingReviewCount", 1);
    }

    /** kixi#700: a share only passes when the viewer could see its original too, and the original is not blocked with them. */
    @Test
    void aShareNeedsAnOriginalTheViewerCouldSeeAndNotBlocked() {
        Sql sql = PostFeedRepository.feedSql(SCOPE, 7L, null, null, null, 10, 0);

        assertThat(sql.statement())
                .contains("posts.shared_post_id IS NULL OR EXISTS (SELECT 1 FROM posts o WHERE o.id = posts.shared_post_id")
                .contains("o.shared_publicly OR (o.institution_id = ANY(:institutionIds)")
                .contains("held.institution_id = o.institution_id")
                .contains("LEAST(o.author_account_id, CAST(:viewerAccountId AS bigint))")
                .contains("posts.type = 'quote' OR (o.deleted_at IS NULL AND o.is_hidden = FALSE");
        assertThat(sql.binds()).containsEntry("shareReportLimit", PostFeedRepository.SHARE_REPORT_LIMIT);
        assertThat(PostFeedRepository.countSql(SCOPE, 7L, null, null, null).statement())
                .contains("posts.shared_post_id IS NULL OR EXISTS");
    }
}
