package ao.creativemode.kixi.feed.service;

import ao.creativemode.kixi.feed.dto.recommended.RecommendedItem;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The ranking behind the recommended feed (kixi#674). Pure and deterministic: the same inputs, the
 * same {@code now} and the same account always give the same order, so it is unit-tested without a
 * database and paging over it is stable within a day.
 *
 * <h2>Score</h2>
 * <pre>
 * post      = 3.0*affinity + 2.0*freshness + 1.5*quality + 1.5*friend + 1.0*scope + 0.25*jitter
 * statement = 3.0*affinity + 1.0*freshness + 1.5*popularity + 1.0*ownSchool + 0.25*jitter (+ resume bonus)
 * </pre>
 * <ul>
 *   <li><b>affinity</b>: what the viewer did, decayed with a 14-day half-life and saturated so a
 *       hundred reactions do not outweigh everything else. An attempt at a statement weighs 3, a
 *       finished one 4; a reaction 1; a comment 2. Several attempts add up, which is the "more
 *       attempts, more interest" rule. Posts match on the statement they were published about
 *       (a simulation card), the author, the subject and the post type.</li>
 *   <li><b>freshness</b>: half-life of 36 hours for a post, 30 days for a statement.</li>
 *   <li><b>quality</b>: reactions + 2*comments + 4*accepted answer, on a log scale.</li>
 *   <li><b>jitter</b>: a seeded pseudo-random in [0,1) keyed by account, day and item. It is the
 *       "controlled random" of the cold start and changes once a day, not on every request.</li>
 * </ul>
 * After scoring, a greedy re-rank applies diversity: it penalises the same author or subject close
 * together and a statement card right after another one, so the feed never fills with one voice.
 */
public final class FeedRecommendationScorer {

    static final double W_AFFINITY = 3.0;
    static final double W_POST_FRESH = 2.0;
    static final double W_STATEMENT_FRESH = 1.0;
    static final double W_QUALITY = 1.5;
    static final double W_FRIEND = 1.5;
    static final double W_SCOPE = 1.0;
    static final double W_JITTER = 0.25;
    static final double RESUME_BONUS = 1.2;
    static final double FINISHED_PENALTY = 0.8;

    static final double SIGNAL_HALF_LIFE_DAYS = 14;
    static final double POST_HALF_LIFE_HOURS = 36;
    static final double STATEMENT_HALF_LIFE_DAYS = 30;

    static final double AUTHOR_PENALTY = 0.5;
    static final double SUBJECT_PENALTY = 0.3;
    static final double STATEMENT_RUN_PENALTY = 0.5;
    static final int AUTHOR_WINDOW = 5;
    static final int SUBJECT_WINDOW = 4;
    static final int STATEMENT_WINDOW = 3;

    private FeedRecommendationScorer() { }

    // ---- inputs ---------------------------------------------------------------------------

    /** Something the viewer did with a post: a reaction (weight 1) or a comment (weight 2). */
    public record Interaction(
            Long authorAccountId, String postType, String subject, Long statementId, double weight, Instant at) { }

    /** An attempt of the viewer at a statement. */
    public record Attempt(Long statementId, String statementTitle, String subject, boolean finished, Instant at) { }

    /** What is known about the viewer. {@code friendIds} are accepted friendships only. */
    public record ViewerProfile(
            Long accountId,
            Set<Long> friendIds,
            Set<Long> classIds,
            Set<Long> institutionIds,
            List<Interaction> interactions,
            List<Attempt> attempts) { }

    /** A candidate post, with the engagement the database already counted for it. */
    public record PostCandidate(
            Long postId,
            Long authorAccountId,
            Long institutionId,
            Long classId,
            String type,
            String subject,
            Long statementId,
            Instant createdAt,
            long reactions,
            long comments,
            boolean hasAcceptedAnswer) { }

    /** A candidate statement. {@code myStatus} is IN_PROGRESS, FINISHED or null. */
    public record StatementCandidate(
            Long statementId,
            String title,
            String subject,
            Long institutionId,
            Instant createdAt,
            long recentAttempts,
            String myStatus) { }

    /** A scored entry. Exactly one of {@code post} and {@code statement} is set. */
    public record Ranked(
            String kind,
            String key,
            double score,
            String reason,
            String subject,
            Long authorAccountId,
            PostCandidate post,
            StatementCandidate statement) { }

    // ---- affinity ---------------------------------------------------------------------------

    /** The viewer's decayed interests, already summed per dimension. Built once per request. */
    static final class Affinity {
        final Map<Long, Double> author = new HashMap<>();
        final Map<String, Double> subjectInteraction = new HashMap<>();
        final Map<String, Double> subjectAttempt = new HashMap<>();
        final Map<String, Double> type = new HashMap<>();
        final Map<Long, Double> statement = new HashMap<>();
        /** The viewer's most recent attempt per subject: the "porque tentaste X" seed. */
        final Map<String, Attempt> latestAttemptBySubject = new HashMap<>();

        static Affinity of(ViewerProfile viewer, Instant now) {
            Affinity affinity = new Affinity();
            for (Interaction event : viewer.interactions()) {
                double w = event.weight() * decay(event.at(), now);
                add(affinity.author, event.authorAccountId(), w);
                add(affinity.subjectInteraction, subjectKey(event.subject()), w);
                add(affinity.type, event.postType(), w);
                if (event.statementId() != null) {
                    add(affinity.statement, event.statementId(), w);
                }
            }
            for (Attempt attempt : viewer.attempts()) {
                double w = (attempt.finished() ? 4.0 : 3.0) * decay(attempt.at(), now);
                add(affinity.statement, attempt.statementId(), w);
                String subject = subjectKey(attempt.subject());
                add(affinity.subjectAttempt, subject, w * 0.6);
                if (subject != null) {
                    affinity.latestAttemptBySubject.merge(subject, attempt,
                            (a, b) -> a.at().isAfter(b.at()) ? a : b);
                }
            }
            return affinity;
        }

        double subject(String subject) {
            String key = subjectKey(subject);
            return key == null ? 0 : subjectInteraction.getOrDefault(key, 0.0) + subjectAttempt.getOrDefault(key, 0.0);
        }

        boolean isEmpty() {
            return author.isEmpty() && subjectInteraction.isEmpty() && subjectAttempt.isEmpty() && statement.isEmpty();
        }

        private static <K> void add(Map<K, Double> map, K key, double value) {
            if (key != null) {
                map.merge(key, value, Double::sum);
            }
        }
    }

    // ---- scoring ----------------------------------------------------------------------------

    /**
     * Scores and re-ranks every candidate.
     *
     * @param limit how many entries to keep at most (the feed is capped, see the service)
     */
    public static List<Ranked> rank(
            ViewerProfile viewer, List<PostCandidate> posts, List<StatementCandidate> statements,
            Instant now, int limit) {
        Affinity affinity = Affinity.of(viewer, now);
        long seed = viewer.accountId() * 1_000_003L + now.getEpochSecond() / 86_400L;

        List<Ranked> scored = new ArrayList<>(posts.size() + statements.size());
        for (PostCandidate post : posts) {
            scored.add(scorePost(viewer, affinity, post, now, seed));
        }
        for (StatementCandidate statement : statements) {
            scored.add(scoreStatement(viewer, affinity, statement, now, seed));
        }
        scored.sort(BY_SCORE);
        return diversify(scored, limit);
    }

    private static final Comparator<Ranked> BY_SCORE = Comparator
            .comparingDouble(Ranked::score).reversed()
            .thenComparing(Ranked::key);

    static Ranked scorePost(ViewerProfile viewer, Affinity affinity, PostCandidate post, Instant now, long seed) {
        double statementAffinity = sat(post.statementId() == null ? 0 : affinity.statement.getOrDefault(post.statementId(), 0.0));
        double authorAffinity = sat(affinity.author.getOrDefault(post.authorAccountId(), 0.0));
        double subjectAffinity = sat(affinity.subject(post.subject()));
        double typeAffinity = sat(affinity.type.getOrDefault(post.type(), 0.0));
        double affinityScore = 0.40 * statementAffinity + 0.30 * authorAffinity
                + 0.22 * subjectAffinity + 0.08 * typeAffinity;

        double freshness = Math.pow(0.5, hoursBetween(post.createdAt(), now) / POST_HALF_LIFE_HOURS);
        double quality = quality(post.reactions(), post.comments(), post.hasAcceptedAnswer());
        boolean friend = viewer.friendIds().contains(post.authorAccountId());
        double scope = viewer.classIds().contains(post.classId()) ? 1.0
                : viewer.institutionIds().contains(post.institutionId()) ? 0.6 : 0.0;

        double score = W_AFFINITY * affinityScore + W_POST_FRESH * freshness + W_QUALITY * quality
                + W_FRIEND * (friend ? 1 : 0) + W_SCOPE * scope + W_JITTER * jitter(seed, "p" + post.postId());

        String reason = postReason(viewer, affinity, post, statementAffinity, authorAffinity, subjectAffinity,
                friend, scope, quality);
        return new Ranked(RecommendedItem.KIND_POST, "p" + post.postId(), score, reason,
                subjectKey(post.subject()), post.authorAccountId(), post, null);
    }

    static Ranked scoreStatement(ViewerProfile viewer, Affinity affinity, StatementCandidate statement, Instant now, long seed) {
        double statementAffinity = sat(affinity.statement.getOrDefault(statement.statementId(), 0.0));
        double subjectAffinity = sat(affinity.subject(statement.subject()));
        double affinityScore = 0.55 * subjectAffinity + 0.45 * statementAffinity;
        boolean finished = "FINISHED".equals(statement.myStatus());
        boolean inProgress = "IN_PROGRESS".equals(statement.myStatus());
        if (finished) {
            affinityScore *= 0.4; // already done: a re-attempt is a weaker suggestion than something new
        }

        double ageDays = hoursBetween(statement.createdAt(), now) / 24.0;
        double freshness = Math.pow(0.5, ageDays / STATEMENT_HALF_LIFE_DAYS);
        double popularity = Math.min(1.0, Math.log1p(statement.recentAttempts()) / Math.log1p(30));
        boolean ownSchool = statement.institutionId() != null && viewer.institutionIds().contains(statement.institutionId());

        double score = W_AFFINITY * affinityScore + W_STATEMENT_FRESH * freshness + W_QUALITY * popularity
                + W_SCOPE * (ownSchool ? 1 : 0) + W_JITTER * jitter(seed, "s" + statement.statementId())
                + (inProgress ? RESUME_BONUS : 0) - (finished ? FINISHED_PENALTY : 0);

        String reason = statementReason(affinity, statement, subjectAffinity, ownSchool, inProgress, finished);
        return new Ranked(RecommendedItem.KIND_STATEMENT, "s" + statement.statementId(), score, reason,
                subjectKey(statement.subject()), null, null, statement);
    }

    // ---- reasons ----------------------------------------------------------------------------

    private static String postReason(
            ViewerProfile viewer, Affinity affinity, PostCandidate post, double statementAffinity,
            double authorAffinity, double subjectAffinity, boolean friend, double scope, double quality) {
        if (statementAffinity >= 0.25 && post.statementId() != null) {
            return "Porque tentaste esta prova";
        }
        if (friend) {
            return "De um amigo teu";
        }
        if (subjectAffinity >= 0.25 && post.subject() != null && !post.subject().isBlank()) {
            String key = subjectKey(post.subject());
            boolean practised = affinity.subjectAttempt.getOrDefault(key, 0.0) >= affinity.subjectInteraction.getOrDefault(key, 0.0);
            return (practised ? "Porque praticas " : "Porque reagiste a publicações de ") + post.subject().trim();
        }
        if (authorAffinity >= 0.25) {
            return "Porque interages com este aluno";
        }
        if (scope >= 1.0) {
            return quality >= 0.3 ? "Em alta na tua turma" : "Da tua turma";
        }
        if (scope > 0) {
            return "Da tua escola";
        }
        if (quality >= 0.45) {
            return "Em alta no Kixi";
        }
        return viewer.attempts().isEmpty() && viewer.interactions().isEmpty() ? "Descobre o que os outros partilham" : "Sugestão para ti";
    }

    private static String statementReason(
            Affinity affinity, StatementCandidate statement, double subjectAffinity,
            boolean ownSchool, boolean inProgress, boolean finished) {
        if (inProgress) {
            return "Tens esta prova a meio: retoma";
        }
        String subject = subjectKey(statement.subject());
        if (!finished && subjectAffinity >= 0.25 && subject != null) {
            Attempt seed = affinity.latestAttemptBySubject.get(subject);
            if (seed != null && seed.statementTitle() != null && !seed.statementTitle().isBlank()
                    && !seed.statementId().equals(statement.statementId())) {
                return "Porque tentaste «" + shorten(seed.statementTitle()) + "»";
            }
            if (affinity.subjectAttempt.getOrDefault(subject, 0.0) > 0) {
                return "Porque praticas " + statement.subject().trim();
            }
            return "Porque reagiste a publicações de " + statement.subject().trim();
        }
        if (finished) {
            return "Já fizeste esta prova: tenta melhorar a nota";
        }
        if (ownSchool) {
            return "Da tua escola";
        }
        if (statement.recentAttempts() >= 3) {
            return "Em alta: " + statement.recentAttempts() + " tentativas nas últimas duas semanas";
        }
        return "Novo enunciado no Kixi";
    }

    private static String shorten(String title) {
        String trimmed = title.trim();
        return trimmed.length() <= 48 ? trimmed : trimmed.substring(0, 47).trim() + "…";
    }

    // ---- diversity --------------------------------------------------------------------------

    /**
     * Greedy re-rank: at each position takes the candidate with the best score once penalised for
     * repeating what was shown just before. Ties fall back to the base score and then the key, so
     * the result is deterministic.
     */
    static List<Ranked> diversify(List<Ranked> sorted, int limit) {
        List<Ranked> remaining = new ArrayList<>(sorted);
        List<Ranked> chosen = new ArrayList<>(Math.min(limit, remaining.size()));
        while (!remaining.isEmpty() && chosen.size() < limit) {
            Ranked best = null;
            double bestAdjusted = Double.NEGATIVE_INFINITY;
            // Hard rule on top of the penalty: never three statement cards in a row while a post is left to show.
            boolean noStatementNow = endsWithTwoStatements(chosen)
                    && remaining.stream().anyMatch(r -> RecommendedItem.KIND_POST.equals(r.kind()));
            for (Ranked candidate : remaining) {
                if (noStatementNow && RecommendedItem.KIND_STATEMENT.equals(candidate.kind())) {
                    continue;
                }
                double adjusted = candidate.score() - penalty(candidate, chosen);
                if (adjusted > bestAdjusted + 1e-12) {
                    best = candidate;
                    bestAdjusted = adjusted;
                }
                // `remaining` is sorted by base score then key, so a strict improvement is needed to displace an earlier one.
            }
            chosen.add(best);
            remaining.remove(best);
        }
        return chosen;
    }

    private static boolean endsWithTwoStatements(List<Ranked> chosen) {
        int n = chosen.size();
        return n >= 2
                && RecommendedItem.KIND_STATEMENT.equals(chosen.get(n - 1).kind())
                && RecommendedItem.KIND_STATEMENT.equals(chosen.get(n - 2).kind());
    }

    static double penalty(Ranked candidate, List<Ranked> chosen) {
        double penalty = 0;
        int n = chosen.size();
        for (int i = Math.max(0, n - AUTHOR_WINDOW); i < n; i++) {
            Ranked previous = chosen.get(i);
            if (candidate.authorAccountId() != null && candidate.authorAccountId().equals(previous.authorAccountId())) {
                penalty += AUTHOR_PENALTY;
            }
        }
        for (int i = Math.max(0, n - SUBJECT_WINDOW); i < n; i++) {
            Ranked previous = chosen.get(i);
            if (candidate.subject() != null && candidate.subject().equals(previous.subject())) {
                penalty += SUBJECT_PENALTY;
            }
        }
        if (RecommendedItem.KIND_STATEMENT.equals(candidate.kind())) {
            for (int i = Math.max(0, n - STATEMENT_WINDOW); i < n; i++) {
                if (RecommendedItem.KIND_STATEMENT.equals(chosen.get(i).kind())) {
                    penalty += STATEMENT_RUN_PENALTY;
                }
            }
        }
        return penalty;
    }

    // ---- helpers ----------------------------------------------------------------------------

    /** Half-life decay of a signal: 1 now, 0.5 after {@link #SIGNAL_HALF_LIFE_DAYS} days. */
    static double decay(Instant at, Instant now) {
        double days = Math.max(0, hoursBetween(at, now)) / 24.0;
        return Math.pow(0.5, days / SIGNAL_HALF_LIFE_DAYS);
    }

    /** Maps an unbounded non-negative sum into [0,1): one reaction ~0.28, five ~0.81. */
    static double sat(double raw) {
        return raw <= 0 ? 0 : 1 - Math.exp(-raw / 3.0);
    }

    static double quality(long reactions, long comments, boolean accepted) {
        double engagement = reactions + 2.0 * comments + (accepted ? 4.0 : 0.0);
        return Math.min(1.0, Math.log1p(engagement) / Math.log1p(25));
    }

    static double hoursBetween(Instant from, Instant to) {
        if (from == null) {
            return 24.0 * 365;
        }
        return Math.max(0, (to.toEpochMilli() - from.toEpochMilli()) / 3_600_000.0);
    }

    /** A subject compared case-insensitively and without stray spaces; null when blank. */
    static String subjectKey(String subject) {
        if (subject == null || subject.isBlank()) {
            return null;
        }
        return subject.trim().toLowerCase(Locale.ROOT);
    }

    /** Deterministic value in [0,1) from the seed and the item (SplitMix64 finaliser). */
    static double jitter(long seed, String key) {
        long z = seed + key.hashCode() * 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        z = z ^ (z >>> 31);
        return (z >>> 11) * 0x1.0p-53;
    }
}
