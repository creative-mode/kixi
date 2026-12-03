package ao.creativemode.kixi.feed.service;

import static org.assertj.core.api.Assertions.assertThat;

import ao.creativemode.kixi.feed.dto.recommended.RecommendedItem;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.Attempt;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.Interaction;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.PostCandidate;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.Ranked;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.StatementCandidate;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.ViewerProfile;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** kixi#674: the ranking is pure, so every rule of the "Para ti" feed is checked without a database. */
class FeedRecommendationScorerTest {

    private static final Instant NOW = Instant.parse("2026-12-02T10:00:00Z");
    private static final Long ME = 7L;

    private static ViewerProfile viewer(List<Interaction> interactions, List<Attempt> attempts) {
        return new ViewerProfile(ME, Set.of(), Set.of(), Set.of(), interactions, attempts);
    }

    private static PostCandidate post(long id, long author, String subject, Long statementId, Duration age, long reactions, long comments) {
        return new PostCandidate(id, author, 1L, 10L, "doubt", subject, statementId, NOW.minus(age), reactions, comments, false);
    }

    private static StatementCandidate statement(long id, String subject, Duration age, long attempts, String mine) {
        return new StatementCandidate(id, "Prova " + id, subject, 1L, NOW.minus(age), attempts, mine);
    }

    @Test
    void theSameInputsAlwaysGiveTheSameOrder() {
        ViewerProfile v = viewer(List.of(new Interaction(20L, "doubt", "Matemática", null, 1, NOW.minus(Duration.ofDays(1)))), List.of());
        List<PostCandidate> posts = List.of(
                post(1, 20, "Matemática", null, Duration.ofHours(5), 3, 1),
                post(2, 21, "Física", null, Duration.ofHours(2), 0, 0),
                post(3, 22, null, null, Duration.ofHours(30), 9, 4));
        List<StatementCandidate> statements = List.of(statement(100, "Matemática", Duration.ofDays(3), 5, null));

        List<Ranked> first = FeedRecommendationScorer.rank(v, posts, statements, NOW, 10);
        List<Ranked> second = FeedRecommendationScorer.rank(v, posts, statements, NOW, 10);

        assertThat(first).isEqualTo(second);
        assertThat(first).hasSize(4);
    }

    @Test
    void aPostAboutAStatementTheViewerTriedBeatsAnEqualPostAboutNothingTheyDid() {
        Attempt tried = new Attempt(50L, "Exame de Matemática 2024", "Matemática", true, NOW.minus(Duration.ofDays(2)));
        ViewerProfile v = viewer(List.of(), List.of(tried));
        PostCandidate aboutIt = post(1, 20, "Matemática", 50L, Duration.ofHours(10), 2, 0);
        PostCandidate other = post(2, 21, "Biologia", 99L, Duration.ofHours(10), 2, 0);

        List<Ranked> ranked = FeedRecommendationScorer.rank(v, List.of(other, aboutIt), List.of(), NOW, 10);

        assertThat(ranked.get(0).key()).isEqualTo("p1");
        assertThat(ranked.get(0).reason()).isEqualTo("Porque tentaste esta prova");
    }

    @Test
    void severalAttemptsMeanMoreInterestThanOne() {
        Instant day = NOW.minus(Duration.ofDays(1));
        ViewerProfile one = viewer(List.of(), List.of(new Attempt(50L, "P", "Química", false, day)));
        ViewerProfile three = viewer(List.of(), List.of(
                new Attempt(50L, "P", "Química", false, day),
                new Attempt(50L, "P", "Química", true, day),
                new Attempt(50L, "P", "Química", true, day)));
        PostCandidate candidate = post(1, 20, "Química", 50L, Duration.ofHours(10), 0, 0);

        double single = FeedRecommendationScorer.scorePost(one, FeedRecommendationScorer.Affinity.of(one, NOW), candidate, NOW, 1).score();
        double triple = FeedRecommendationScorer.scorePost(three, FeedRecommendationScorer.Affinity.of(three, NOW), candidate, NOW, 1).score();

        assertThat(triple).isGreaterThan(single);
    }

    @Test
    void anOldSignalCountsLessThanARecentOne() {
        assertThat(FeedRecommendationScorer.decay(NOW, NOW)).isEqualTo(1.0);
        assertThat(FeedRecommendationScorer.decay(NOW.minus(Duration.ofDays(14)), NOW)).isCloseTo(0.5, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(FeedRecommendationScorer.decay(NOW.minus(Duration.ofDays(40)), NOW))
                .isLessThan(FeedRecommendationScorer.decay(NOW.minus(Duration.ofDays(3)), NOW));
    }

    @Test
    void freshnessAndEngagementDecideWithoutAnySignal() {
        ViewerProfile cold = viewer(List.of(), List.of());
        PostCandidate fresh = post(1, 20, null, null, Duration.ofHours(1), 6, 2);
        PostCandidate stale = post(2, 21, null, null, Duration.ofDays(20), 0, 0);

        List<Ranked> ranked = FeedRecommendationScorer.rank(cold, List.of(stale, fresh), List.of(), NOW, 10);

        assertThat(ranked.get(0).key()).isEqualTo("p1");
    }

    @Test
    void theColdStartRandomnessIsStableWithinADayAndDiffersBetweenAccounts() {
        ViewerProfile a = viewer(List.of(), List.of());
        ViewerProfile b = new ViewerProfile(8L, Set.of(), Set.of(), Set.of(), List.of(), List.of());
        List<PostCandidate> posts = new java.util.ArrayList<>();
        for (long i = 1; i <= 12; i++) {
            posts.add(post(i, 100 + i, null, null, Duration.ofHours(12), 1, 0));
        }

        List<String> morning = keys(FeedRecommendationScorer.rank(a, posts, List.of(), NOW, 12));
        List<String> evening = keys(FeedRecommendationScorer.rank(a, posts, List.of(), NOW.plus(Duration.ofHours(1)), 12));
        List<String> other = keys(FeedRecommendationScorer.rank(b, posts, List.of(), NOW, 12));

        assertThat(evening).hasSameSizeAs(morning);
        assertThat(other).isNotEqualTo(morning);
    }

    @Test
    void jitterStaysInsideZeroAndOne() {
        for (long seed = 0; seed < 200; seed++) {
            double value = FeedRecommendationScorer.jitter(seed, "p" + seed);
            assertThat(value).isBetween(0.0, 1.0).isNotEqualTo(1.0);
        }
    }

    @Test
    void oneAuthorDoesNotFillTheTopOfTheFeed() {
        ViewerProfile v = viewer(List.of(new Interaction(20L, "doubt", null, null, 3, NOW.minus(Duration.ofHours(3)))), List.of());
        List<PostCandidate> posts = new java.util.ArrayList<>();
        for (long i = 1; i <= 5; i++) {
            posts.add(post(i, 20, null, null, Duration.ofHours(2), 2, 0));
        }
        for (long i = 6; i <= 10; i++) {
            posts.add(post(i, 30 + i, null, null, Duration.ofHours(3), 2, 0));
        }

        List<Ranked> ranked = FeedRecommendationScorer.rank(v, posts, List.of(), NOW, 10);

        long fromTheFavouriteAuthorInTheFirstFour = ranked.subList(0, 4).stream()
                .filter(r -> r.authorAccountId() == 20L).count();
        assertThat(fromTheFavouriteAuthorInTheFirstFour).isLessThan(4);
    }

    @Test
    void statementCardsDoNotComeInRuns() {
        ViewerProfile v = viewer(List.of(), List.of(new Attempt(1L, "A", "Matemática", true, NOW.minus(Duration.ofDays(1)))));
        List<StatementCandidate> statements = List.of(
                statement(11, "Matemática", Duration.ofDays(2), 9, null),
                statement(12, "Matemática", Duration.ofDays(2), 8, null),
                statement(13, "Matemática", Duration.ofDays(2), 7, null),
                statement(14, "Matemática", Duration.ofDays(2), 6, null));
        List<PostCandidate> posts = List.of(
                post(1, 21, "Física", null, Duration.ofHours(2), 3, 1),
                post(2, 22, "Biologia", null, Duration.ofHours(3), 3, 1),
                post(3, 23, "História", null, Duration.ofHours(4), 3, 1));

        List<Ranked> ranked = FeedRecommendationScorer.rank(v, posts, statements, NOW, 10);

        // Three statement cards in a row are only allowed once there is no post left to put between them.
        boolean threeInARowWithPostsLeft = false;
        for (int i = 0; i + 2 < ranked.size(); i++) {
            boolean run = ranked.subList(i, i + 3).stream().allMatch(r -> r.kind().equals(RecommendedItem.KIND_STATEMENT));
            boolean postLeft = ranked.subList(i + 3, ranked.size()).stream().anyMatch(r -> r.kind().equals(RecommendedItem.KIND_POST));
            threeInARowWithPostsLeft |= run && postLeft;
        }
        assertThat(threeInARowWithPostsLeft).isFalse();
    }

    @Test
    void aStatementLeftHalfWayIsOfferedAgainAndOneAlreadyDoneIsDemoted() {
        ViewerProfile v = viewer(List.of(), List.of());
        StatementCandidate halfWay = statement(1, "Física", Duration.ofDays(60), 0, "IN_PROGRESS");
        StatementCandidate done = statement(2, "Física", Duration.ofDays(60), 0, "FINISHED");
        StatementCandidate fresh = statement(3, "Física", Duration.ofDays(60), 0, null);

        List<Ranked> ranked = FeedRecommendationScorer.rank(v, List.of(), List.of(done, fresh, halfWay), NOW, 10);

        assertThat(ranked.get(0).key()).isEqualTo("s1");
        assertThat(ranked.get(0).reason()).isEqualTo("Tens esta prova a meio: retoma");
        assertThat(ranked.get(2).key()).isEqualTo("s2");
        assertThat(ranked.get(2).reason()).startsWith("Já fizeste esta prova");
    }

    @Test
    void theReasonNamesTheStatementTheViewerTriedWhenTheSubjectMatches() {
        ViewerProfile v = viewer(List.of(), List.of(
                new Attempt(1L, "Exame de Matemática 2024", "Matemática", true, NOW.minus(Duration.ofDays(1))),
                new Attempt(1L, "Exame de Matemática 2024", "Matemática", true, NOW.minus(Duration.ofDays(2)))));

        List<Ranked> ranked = FeedRecommendationScorer.rank(v, List.of(),
                List.of(statement(2, "matemática", Duration.ofDays(5), 0, null)), NOW, 10);

        assertThat(ranked.get(0).reason()).isEqualTo("Porque tentaste «Exame de Matemática 2024»");
    }

    @Test
    void aFriendAndTheViewersOwnClassAreBoostedAndExplained() {
        ViewerProfile v = new ViewerProfile(ME, Set.of(20L), Set.of(10L), Set.of(1L), List.of(), List.of());
        PostCandidate byFriend = new PostCandidate(1L, 20L, 2L, 99L, "doubt", null, null, NOW.minus(Duration.ofHours(6)), 0, 0, false);
        PostCandidate sameClass = new PostCandidate(2L, 21L, 1L, 10L, "doubt", null, null, NOW.minus(Duration.ofHours(6)), 0, 0, false);
        PostCandidate stranger = new PostCandidate(3L, 22L, 2L, 99L, "doubt", null, null, NOW.minus(Duration.ofHours(6)), 0, 0, false);

        List<Ranked> ranked = FeedRecommendationScorer.rank(v, List.of(stranger, sameClass, byFriend), List.of(), NOW, 10);

        assertThat(ranked.get(2).key()).isEqualTo("p3");
        assertThat(ranked.stream().filter(r -> r.key().equals("p1")).findFirst().orElseThrow().reason()).isEqualTo("De um amigo teu");
        assertThat(ranked.stream().filter(r -> r.key().equals("p2")).findFirst().orElseThrow().reason()).isEqualTo("Da tua turma");
    }

    @Test
    void theLimitCapsTheRanking() {
        ViewerProfile v = viewer(List.of(), List.of());
        List<PostCandidate> posts = new java.util.ArrayList<>();
        for (long i = 1; i <= 30; i++) {
            posts.add(post(i, 100 + i, null, null, Duration.ofHours(i), 0, 0));
        }
        assertThat(FeedRecommendationScorer.rank(v, posts, List.of(), NOW, 12)).hasSize(12);
    }

    private static List<String> keys(List<Ranked> ranked) {
        return ranked.stream().map(Ranked::key).toList();
    }
}
