package ao.creativemode.kixi.feed.dto.recommended;

import ao.creativemode.kixi.feed.dto.post.PostResponse;

/**
 * One entry of the recommended feed (kixi#674): either a post of another student or a card that
 * suggests a statement to practise. Exactly one of {@code post} and {@code statement} is set,
 * according to {@code kind}.
 *
 * @param kind      {@code post} or {@code statement_suggestion}
 * @param reason    short, human reason in Portuguese («Porque tentaste a prova …»)
 * @param canComment whether the viewer may comment on the post: false for a post that comes from
 *                   another school (only reacting and reporting are open there)
 */
public record RecommendedItem(
        String kind,
        String reason,
        boolean canComment,
        PostResponse post,
        StatementSuggestion statement
) {
    public static final String KIND_POST = "post";
    public static final String KIND_STATEMENT = "statement_suggestion";

    /**
     * What a statement card needs to render. Only public catalog facts: nothing about who else
     * tried it beyond a count.
     *
     * @param myStatus     {@code IN_PROGRESS}, {@code FINISHED} or null when the viewer never tried it
     * @param recentAttempts how many attempts the statement had in the last two weeks
     */
    public record StatementSuggestion(
            Long id,
            String title,
            String examType,
            String subject,
            String schoolName,
            String myStatus,
            long recentAttempts
    ) { }
}
