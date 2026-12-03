package ao.creativemode.kixi.feed.repository;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** kixi#674: the privacy rules of the candidate SQL are checked as text, without a database. */
class RecommendedFeedRepositoryTest {

    @Test
    void postsComeOnlyFromPublicSharingOrTheViewersOwnClasses() {
        String sql = RecommendedFeedRepository.POST_CANDIDATES;
        assertThat(sql).contains("p.shared_publicly").contains("p.class_id = ANY(:classIds)");
        // every source is filtered; there is no source that reads the whole table
        assertThat(sql.split("FROM posts p", -1)).hasSize(3); // exactly two sources, both filtered
        assertThat(sql.split("p.deleted_at IS NULL AND p.is_hidden = FALSE", -1)).hasSize(3);
    }

    @Test
    void theViewersOwnPostsHiddenOnesBlockedAccountsAndReportedPostsAreLeftOut() {
        String sql = RecommendedFeedRepository.POST_CANDIDATES;
        assertThat(sql.split("p.author_account_id <> :viewer", -1)).hasSize(3);
        assertThat(sql).contains("moderation_blocks blk")
                .contains("LEAST(p.author_account_id, CAST(:viewer AS bigint))")
                .contains("GREATEST(p.author_account_id, CAST(:viewer AS bigint))")
                .contains("post_reports rep").contains("< :reportLimit");
        assertThat(sql).contains("k.is_hidden = FALSE");
    }

    @Test
    void statementsAreTheVisibleLiveOnesTheCatalogAlreadyLists() {
        String sql = RecommendedFeedRepository.STATEMENT_CANDIDATES;
        assertThat(sql.split("s.deleted_at IS NULL AND s.visible = TRUE", -1)).hasSize(4);
        assertThat(sql).doesNotContain("email");
    }

    @Test
    void everyQueryIsBoundedAndNeverReturnsPersonalData() {
        assertThat(RecommendedFeedRepository.INTERACTIONS).contains("LIMIT 300");
        assertThat(RecommendedFeedRepository.ATTEMPTS).contains("LIMIT 300");
        assertThat(RecommendedFeedRepository.POST_CANDIDATES).contains("LIMIT :cap");
        assertThat(RecommendedFeedRepository.STATEMENT_CANDIDATES).contains("LIMIT :cap");
        for (String sql : new String[] {
                RecommendedFeedRepository.INTERACTIONS, RecommendedFeedRepository.ATTEMPTS,
                RecommendedFeedRepository.FRIENDS, RecommendedFeedRepository.POST_CANDIDATES,
                RecommendedFeedRepository.STATEMENT_CANDIDATES}) {
            assertThat(sql.toLowerCase()).doesNotContain("email").doesNotContain("password");
        }
    }

    @Test
    void onlyAcceptedFriendshipsCount() {
        assertThat(RecommendedFeedRepository.FRIENDS).contains("status = 'ACCEPTED'").contains("deleted_at IS NULL");
    }
}
